package com.noop.ui.goose

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Air
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.BuildConfig
import com.noop.analytics.BreathPhase
import com.noop.analytics.BreathProtocolCatalog
import com.noop.analytics.BreathProtocolMode
import com.noop.analytics.DaytimeStress
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreStress
import com.noop.data.HrSample
import com.noop.ui.AppViewModel
import com.noop.prefs.NoopPrefs
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

// =============================================================================
// 1. NATIVE DAYTIME STRESS MONITOR — SM-18-STRESS (LAYER B INSTRUMENT MODE)
// =============================================================================

@Composable
fun GooseStressScreen(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenBreathe: () -> Unit,
    onOpenSleep: () -> Unit = {},
    onOpenWorkout: (com.noop.data.WorkoutRow) -> Unit = {},
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    var personalBaseline by remember { mutableStateOf(NoopPrefs.stressPersonalBaseline(context)) }
    var loadedDay by remember(selectedDate) { mutableStateOf<CoreStress.Day?>(null) }
    var loadedHr by remember(selectedDate) { mutableStateOf<List<TimedDatum>>(emptyList()) }
    var loadedHrGrain by remember(selectedDate) { mutableStateOf("5 MIN MEAN") }
    var loadedNight by remember(selectedDate) { mutableStateOf<CoreRead.Night?>(null) }
    var loading by remember(selectedDate) { mutableStateOf(true) }
    val zone = remember { ZoneId.systemDefault() }

    val dayWorkouts = remember(workouts, selectedDate, zone) {
        workouts.filter {
            Instant.ofEpochSecond(it.startTs).atZone(zone).toLocalDate() == selectedDate
        }.sortedBy { it.startTs }
    }

    LaunchedEffect(selectedDate, personalBaseline, coreRevision) {
        loading = true
        val (dayStart, dayEnd) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
        withContext(Dispatchers.IO) {
            CoreRead.open(context)
            val dayKey = selectedDate.toString()
            val nightFrom = selectedDate.minusDays(1).atTime(15, 0).atZone(zone).toEpochSecond()
            val mainNight = CoreRead.nights(nightFrom, dayEnd).maxByOrNull { it.endTs - it.startTs }
            val fineBuckets = runCatching {
                viewModel.repo.hrBucketsUnion(viewModel.activeStrapId, dayStart, dayEnd, 60L)
            }.getOrNull().orEmpty()
            val (hrData, grainTag) = if (fineBuckets.isNotEmpty()) {
                fineBuckets.map { TimedDatum(it.bucket, it.avgBpm) } to "60S HR"
            } else {
                CoreRead.heartRate(dayStart, dayEnd).map { TimedDatum(it.ts, it.bpm) } to "5 MIN MEAN"
            }
            val coreDay = if (CoreReaderState.coreAvailable) {
                CoreStress.day(day = dayKey, personalBaseline = personalBaseline)
            } else {
                val hr = CoreRead.heartRate(dayStart, dayEnd)
                if (hr.isEmpty()) null else {
                    val tzOffsetSec = zone.rules.getOffset(Instant.ofEpochSecond(dayStart)).totalSeconds.toLong()
                    val res = DaytimeStress.analyze(
                        hr = hr.map { HrSample(deviceId = viewModel.activeStrapId, ts = it.ts, bpm = it.bpm.roundToInt()) },
                        rr = emptyList(),
                        tzOffsetSeconds = tzOffsetSec,
                        includeTimeline = true,
                    )
                    CoreStress.Day(
                        result = res,
                        usesPersonalBaseline = false,
                        windowStartTs = selectedDate.atTime(DaytimeStress.wakingStartHour, 0).atZone(zone).toEpochSecond(),
                        windowEndTs = selectedDate.atTime(DaytimeStress.wakingEndHour, 0).atZone(zone).toEpochSecond(),
                        windowSource = "fallback",
                        densityMode = "1hz",
                    )
                }
            }
            val hasPoints = coreDay != null && (coreDay.result.hours.isNotEmpty() || coreDay.result.timeline.isNotEmpty())
            loadedDay = if (hasPoints) {
                coreDay
            } else if (BuildConfig.ENABLE_DEMO && !viewModel.live.value.connected) {
                buildSyntheticDemoStressDay(selectedDate, zone, viewModel, personalBaseline)
            } else {
                coreDay
            }
            loadedHr = hrData
            loadedHrGrain = grainTag
            loadedNight = mainNight
        }
        loading = false
    }

    val state = remember(loading, selectedDate, zone, loadedDay) {
        StressStateReducer.reduce(
            loading = loading,
            date = selectedDate,
            zone = zone,
            stressDay = loadedDay,
        )
    }
    val portraitScrollState = rememberScrollState()
    if (LocalGooseLandscapeFullScreenActive.current) {
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Daytime Stress",
            subtitle = "$selectedDate · AUTONOMIC LOAD",
            onBack = onBack,
            instrumentMode = true,
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(portraitScrollState),
            ) {
                when (state) {
                    StressUiState.Loading -> {
                        GooseInstrumentPanel(title = "STRESS CURVE") {
                            Text("—", style = GooseType.MonoHero, modifier = Modifier.padding(vertical = 20.dp))
                        }
                    }
                    is StressUiState.Empty -> {
                        GooseInstrumentPanel(title = "STRESS CURVE") {
                            GooseEmptyState(
                                title = "No daytime stress samples",
                                reason = "NO DAYTIME SAMPLES FOR $selectedDate",
                                actionLabel = "BREATHE",
                                onAction = onOpenBreathe,
                            )
                        }
                    }
                    is StressUiState.Scored -> {
                        val res = state.day.result
                        val allPoints = remember(res) {
                            (if (res.timeline.isNotEmpty()) res.timeline else res.hours).sortedBy { it.startTs }
                        }

                        if (res.sustainedHigh) {
                            GooseInstrumentPanel(
                                title = "AUTONOMIC RECOVERY PROMPT",
                                trailing = "${res.sustainedRun}H ELEVATED",
                                trailingColor = tokens.signalWarning,
                            ) {
                                GooseStatusStrip(
                                    title = "Sustained high stress · ${res.sustainedRun}h",
                                    detail = "Guided exhale pacing downshifts autonomic load",
                                    dotColor = tokens.signalWarning,
                                    actionLabel = "BREATHE",
                                    onAction = onOpenBreathe,
                                )
                            }
                            Spacer(Modifier.height(10.dp))
                        }

                        val modeTag = buildString {
                            append(if (state.isSleepAnchored) "SLEEP-ANCHORED" else "FALLBACK 06–22")
                            if (state.isBanked30s) append(" · 30S BANKED")
                        }
                        val stressDatasetKey = remember(selectedDate, personalBaseline, zone.id, coreRevision, allPoints.size, loadedHr.size) {
                            DatasetKey(
                                sourceIdentity = viewModel.activeStrapId.ifBlank { "core" },
                                metricKey = "stress_hr_day:${personalBaseline}",
                                windowKey = selectedDate.toString(),
                                zoneId = zone.id,
                                revision = coreRevision,
                            )
                        }
                        val preparedDay = remember(stressDatasetKey, allPoints, loadedHr, loadedNight, dayWorkouts, state.windowStartTs, state.windowEndTs) {
                            GooseDayChartMath.prepareDayChart(
                                date = selectedDate,
                                zone = zone,
                                hrSamples = loadedHr,
                                hrGrainTag = loadedHrGrain,
                                stressPoints = allPoints,
                                stressDensityMode = state.densityMode,
                                stressWindow = EpochWindow(state.windowStartTs, state.windowEndTs),
                                dayMeanStress = res.dayMean,
                                mainNight = loadedNight,
                                workouts = dayWorkouts,
                            )
                        }

                        val peakStr = res.peak?.level?.let { String.format(Locale.US, "%.1f", it) } ?: "—"
                        val meanStr = res.dayMean?.let { String.format(Locale.US, "%.1f / 3.0", it) } ?: "—"
                        val rangeStrip = "MEAN $meanStr · PEAK $peakStr · HIGH ${res.highStressMinutes}m"

                        GooseInstrumentPanel(
                            title = "24H STRESS & HEART RATE",
                            trailing = modeTag,
                            trailingColor = tokens.contentTertiary,
                        ) {
                            GooseDayStressHrChart(
                                prepared = preparedDay,
                                datasetKey = stressDatasetKey,
                                title = "Stress (0–3) & HR",
                                kicker = "AUTONOMIC LOAD",
                                restValue = meanStr,
                                restTag = "DAY MEAN",
                                restLegend = loadedHrGrain,
                                rangeStripText = rangeStrip,
                                onOpenSleep = onOpenSleep,
                                onOpenWorkoutId = { wid ->
                                    dayWorkouts.firstOrNull { "workout:${it.deviceId}:${it.startTs}:${it.sport}" == wid }
                                        ?.let(onOpenWorkout)
                                },
                            )
                        }

                        Spacer(Modifier.height(6.dp))

                        val anchorStr = if (state.isSleepAnchored) "SLEEP-ANCHORED" else "FALLBACK 06–22"
                        val winStr = "${GooseLogic.formatEpochTime(state.windowStartTs)}–${GooseLogic.formatEpochTime(state.windowEndTs)}"
                        val densityStr = if (state.isBanked30s) "30S" else "1HZ"
                        val sigStr = if (res.hrOnlyFallback) "HR" else "HR+HRV"
                        val baseStr = if (state.day.usesPersonalBaseline) "PERSONAL" else "DAY-REL"
                        Text(
                            text = "$anchorStr $winStr · $densityStr $sigStr · ${res.activityMaskedHours}H MASKED · $baseStr",
                            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Personal Baseline Toggle + Breathwork entry
                GooseInstrumentPanel(title = "SCORING & DOWNSHIFT") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Personal Baseline Stress", style = GooseType.CardTitle.copy(fontSize = 14.sp))
                            Text(
                                text = if (personalBaseline) "Scored against multi-day personal calm HR/HRV"
                                else "Scored relative to today's calmest waking hours",
                                style = GooseType.MonoCaption,
                            )
                        }
                        Switch(
                            checked = personalBaseline,
                            onCheckedChange = { enabled ->
                                personalBaseline = enabled
                                NoopPrefs.setStressPersonalBaseline(context, enabled)
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = tokens.signalStrain,
                                checkedTrackColor = tokens.signalStrain.copy(alpha = 0.28f),
                                uncheckedThumbColor = tokens.contentSecondary,
                                uncheckedTrackColor = tokens.surfaceElevated,
                            ),
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    GoosePrimaryButton(
                        text = "Guided Breathwork",
                        icon = Icons.Rounded.Air,
                        onClick = onOpenBreathe,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Spacer(Modifier.height(32.dp))
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

// =============================================================================
// 2. NATIVE GUIDED BREATHWORK PACER (LAYER B INSTRUMENT MODE)
// =============================================================================

@Composable
fun GooseBreatheScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val lifecycleOwner = LocalLifecycleOwner.current
    val live by viewModel.live.collectAsStateWithLifecycle()
    val bpm by viewModel.bpm.collectAsStateWithLifecycle()

    val playableProtocols = remember {
        BreathProtocolCatalog.watchSubset.filter { it.mode == BreathProtocolMode.PLAYABLE && it.stages.isNotEmpty() }
            .ifEmpty { BreathProtocolCatalog.all.filter { it.stages.isNotEmpty() }.take(6) }
    }
    var selectedIdx by remember { mutableIntStateOf(0) }
    val protocol = playableProtocols[selectedIdx.coerceIn(0, playableProtocols.lastIndex)]

    var running by remember { mutableStateOf(false) }
    var resetNonce by remember { mutableIntStateOf(0) }
    var elapsedSec by remember { mutableLongStateOf(0L) }
    var activePhaseType by remember { mutableStateOf<BreathPhase?>(null) }
    var startBpm by remember { mutableStateOf<Int?>(null) }
    var startRmssdMs by remember { mutableStateOf<Double?>(null) }

    val scopeWindow = remember(live.rrRecent) { live.rrRecent.takeLast(24) }
    val rollingRmssd = remember(scopeWindow) { computeRollingRmssdMs(scopeWindow) }

    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.requestRealtimeHr()
            try {
                awaitCancellation()
            } finally {
                viewModel.releaseRealtimeHr()
            }
        }
    }

    val phaseAccent = when {
        !running -> tokens.contentSecondary
        activePhaseType == BreathPhase.INHALE -> tokens.signalSleep
        activePhaseType == BreathPhase.EXHALE -> tokens.signalRecoveryHigh
        else -> tokens.signalStrain
    }
    val currentBpm = bpm ?: live.heartRate

    LaunchedEffect(running, currentBpm, rollingRmssd) {
        if (running) {
            if (startBpm == null && currentBpm != null) startBpm = currentBpm
            if (startRmssdMs == null && rollingRmssd != null) startRmssdMs = rollingRmssd
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Guided Breathwork",
            subtitle = protocol.title.uppercase(),
            onBack = onBack,
            instrumentMode = true,
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                BreatheProtocolChipsRow(
                    protocols = playableProtocols,
                    selectedIdx = selectedIdx,
                    eduSubtitle = protocol.edu,
                    onSelect = { idx ->
                        selectedIdx = idx
                        running = false
                        resetNonce++
                        elapsedSec = 0L
                        activePhaseType = null
                        startBpm = null
                        startRmssdMs = null
                    },
                )

                BreathePacerPanel(
                    protocol = protocol,
                    resetNonce = resetNonce,
                    running = running,
                    currentBpm = currentBpm,
                    onElapsedSecChanged = { sec -> if (sec != elapsedSec) elapsedSec = sec },
                    onPhaseChanged = { phase -> if (phase != activePhaseType) activePhaseType = phase },
                    onToggleRun = { running = !running },
                    onReset = {
                        running = false
                        resetNonce++
                        elapsedSec = 0L
                        activePhaseType = null
                        startBpm = null
                        startRmssdMs = null
                    },
                )

                Spacer(Modifier.height(12.dp))

                BreatheBiofeedbackPanel(
                    connected = live.connected,
                    scopeWindow = scopeWindow,
                    rollingRmssdMs = rollingRmssd,
                    traceColor = phaseAccent,
                    elapsedSec = elapsedSec,
                    startBpm = startBpm,
                    currentBpm = currentBpm,
                    startRmssdMs = startRmssdMs,
                )

                Spacer(Modifier.height(32.dp))
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun BreatheProtocolChipsRow(
    protocols: List<com.noop.analytics.BreathProtocol>,
    selectedIdx: Int,
    eduSubtitle: String,
    onSelect: (Int) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        protocols.forEachIndexed { idx, p ->
            val active = idx == selectedIdx
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (active) tokens.contentPrimary else tokens.surfaceElevated)
                    .border(
                        0.5.dp,
                        if (active) tokens.contentPrimary else tokens.borderGridRule,
                        RoundedCornerShape(8.dp),
                    )
                    .goosePressable(pressedScale = 0.96f) { onSelect(idx) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = p.title,
                    style = GooseType.MonoLabel.copy(
                        fontSize = 10.sp,
                        color = if (active) tokens.contentOnPrimarySurface else tokens.contentPrimary,
                    ),
                )
            }
        }
    }

    Text(
        text = eduSubtitle,
        style = GooseType.Caption.copy(color = tokens.contentSecondary),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(bottom = 10.dp),
    )
}

@Composable
private fun BreathePacerPanel(
    protocol: com.noop.analytics.BreathProtocol,
    resetNonce: Int,
    running: Boolean,
    currentBpm: Int?,
    onElapsedSecChanged: (Long) -> Unit,
    onPhaseChanged: (BreathPhase?) -> Unit,
    onToggleRun: () -> Unit,
    onReset: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val lifecycleOwner = LocalLifecycleOwner.current
    var elapsedMs by remember(protocol, resetNonce) { mutableLongStateOf(0L) }

    LaunchedEffect(running, protocol, resetNonce, lifecycleOwner) {
        if (!running) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(100L)
                elapsedMs += 100L
            }
        }
    }

    val cycleMs = remember(protocol) { protocol.stages.sumOf { it.durationMs }.coerceAtLeast(1_000) }
    val cadenceLabel = remember(protocol) {
        protocol.stages.joinToString("-") { "${(it.durationMs / 1000.0).roundToInt()}" }
    }
    val inCycleMs = (elapsedMs % cycleMs).toInt()
    var acc = 0
    var activeStage = protocol.stages.first()
    var stageOffsetMs = 0
    for (st in protocol.stages) {
        if (inCycleMs < acc + st.durationMs) {
            activeStage = st
            stageOffsetMs = inCycleMs - acc
            break
        }
        acc += st.durationMs
    }
    val stageFraction = (stageOffsetMs.toFloat() / activeStage.durationMs.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
    val remainingSec = ((activeStage.durationMs - stageOffsetMs + 999) / 1000).coerceAtLeast(1)
    val elapsedSec = elapsedMs / 1000L
    val hasElapsed = elapsedMs > 0L

    LaunchedEffect(elapsedSec) { onElapsedSecChanged(elapsedSec) }
    val reportedPhase = if (running) activeStage.type else null
    LaunchedEffect(reportedPhase) { onPhaseChanged(reportedPhase) }

    val targetOrbScale = when {
        !running -> 0.55f
        activeStage.type == BreathPhase.INHALE -> 0.45f + 0.50f * stageFraction
        activeStage.type == BreathPhase.EXHALE -> 0.95f - 0.50f * stageFraction
        else -> 0.90f
    }
    val orbScaleState = animateFloatAsState(
        targetValue = targetOrbScale,
        animationSpec = tween(durationMillis = 120, easing = FastOutSlowInEasing),
        label = "breathe_orb_scale",
    )

    val phaseLabel = when {
        !running -> "READY"
        activeStage.type == BreathPhase.INHALE -> "INHALE"
        activeStage.type == BreathPhase.EXHALE -> "EXHALE"
        else -> "HOLD"
    }
    val phaseAccent = when {
        !running -> tokens.contentSecondary
        activeStage.type == BreathPhase.INHALE -> tokens.signalSleep
        activeStage.type == BreathPhase.EXHALE -> tokens.signalRecoveryHigh
        else -> tokens.signalStrain
    }

    GooseInstrumentPanel(
        title = protocol.subtitle.uppercase(),
        trailing = currentBpm?.let { "HR $it BPM" } ?: "LOCAL PACER",
        trailingColor = if (currentBpm != null) tokens.signalRecoveryHigh else tokens.contentTertiary,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp),
            contentAlignment = Alignment.Center,
        ) {
            BreathePacerOrb(
                orbScaleState = orbScaleState,
                phaseAccent = phaseAccent,
                borderColor = tokens.borderGridRule,
            )
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = phaseLabel,
                    style = GooseType.MonoLabel.copy(color = phaseAccent, fontSize = 12.sp),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (running) "${remainingSec}s" else cadenceLabel,
                    style = GooseType.MonoHero.copy(fontSize = 36.sp, lineHeight = 40.sp),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = String.format(Locale.US, "%02d:%02d", elapsedSec / 60L, elapsedSec % 60L),
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GoosePrimaryButton(
                text = if (running) "Pause" else if (hasElapsed) "Resume" else "Start",
                icon = if (running) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                onClick = onToggleRun,
                modifier = Modifier.weight(1.3f),
            )
            GooseGhostButton(
                text = "Reset",
                icon = Icons.Rounded.Refresh,
                enabled = hasElapsed,
                onClick = onReset,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun BreathePacerOrb(
    orbScaleState: State<Float>,
    phaseAccent: Color,
    borderColor: Color,
) {
    Spacer(
        modifier = Modifier
            .size(196.dp)
            .drawWithCache {
                val maxR = size.minDimension / 2f
                val outerRadius = maxR - 2.dp.toPx()
                val minActiveR = 24.dp.toPx()
                val outerStroke = Stroke(width = 1.dp.toPx())
                val activeStroke = Stroke(width = 2.dp.toPx())
                val fillAccent = phaseAccent.copy(alpha = 0.16f)
                onDrawBehind {
                    drawCircle(
                        color = borderColor,
                        radius = outerRadius,
                        style = outerStroke,
                    )
                    val activeR = (maxR * orbScaleState.value).coerceAtLeast(minActiveR)
                    drawCircle(
                        color = fillAccent,
                        radius = activeR,
                    )
                    drawCircle(
                        color = phaseAccent,
                        radius = activeR,
                        style = activeStroke,
                    )
                }
            },
    )
}

internal fun formatBreatheBiofeedbackDelta(
    elapsedSec: Long,
    startBpm: Int?,
    currentBpm: Int?,
    startRmssdMs: Double?,
    currentRmssdMs: Double?,
): String? {
    if (elapsedSec < 30L) return null
    val parts = ArrayList<String>(2)
    if (startBpm != null && currentBpm != null) {
        val diff = currentBpm - startBpm
        val sign = if (diff > 0) "+" else ""
        parts.add("HR $startBpm→$currentBpm bpm ($sign$diff)")
    }
    if (startRmssdMs != null && currentRmssdMs != null && startRmssdMs.isFinite() && currentRmssdMs.isFinite()) {
        val s = startRmssdMs.roundToInt()
        val c = currentRmssdMs.roundToInt()
        val diff = c - s
        val sign = if (diff > 0) "+" else ""
        parts.add("RMSSD $s→$c ms ($sign$diff)")
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString("  ·  ")
}

@Composable
private fun BreatheBiofeedbackPanel(
    connected: Boolean,
    scopeWindow: List<Int>,
    rollingRmssdMs: Double?,
    traceColor: Color,
    elapsedSec: Long,
    startBpm: Int?,
    currentBpm: Int?,
    startRmssdMs: Double?,
) {
    val tokens = GooseTheme.tokens
    val deltaStrip = remember(elapsedSec, startBpm, currentBpm, startRmssdMs, rollingRmssdMs) {
        formatBreatheBiofeedbackDelta(elapsedSec, startBpm, currentBpm, startRmssdMs, rollingRmssdMs)
    }

    GooseInstrumentPanel(
        title = "LIVE R-R BIOFEEDBACK",
        trailing = rollingRmssdMs?.let { "RMSSD ${it.roundToInt()} ms" }
            ?: if (connected) "STREAMING" else "LOCAL PACER",
        trailingColor = if (rollingRmssdMs != null) tokens.signalRecoveryHigh else tokens.contentTertiary,
    ) {
        if (scopeWindow.isEmpty()) {
            GooseStatusStrip(
                title = if (connected) "Awaiting live R-R beats" else "Strap offline",
                detail = if (connected) "Real-time beat intervals stream automatically during breathwork"
                else "Local breath pacer active without live R-R feed",
                dotColor = if (connected) tokens.signalSleep else tokens.contentTertiary,
            )
        } else {
            LiveRrOscilloscopeFrame(
                samplesMs = scopeWindow,
                traceColor = traceColor,
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = scopeWindow.takeLast(6).joinToString(" · ") + " ms",
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${scopeWindow.size} BEATS",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    maxLines = 1,
                )
            }
        }
        if (deltaStrip != null) {
            Spacer(Modifier.height(8.dp))
            GooseHairlineDivider()
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "START → NOW",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    maxLines = 1,
                )
                Text(
                    text = deltaStrip,
                    style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Demo-only sleep-anchored waking stress curve when SwiftCore has no live strap HR on a demo build.
 * Anchors to the demo night's actual wake boundary (+15m buffer) and masks seeded workout windows.
 */
private fun buildSyntheticDemoStressDay(
    selectedDate: LocalDate,
    zone: ZoneId,
    viewModel: AppViewModel,
    personalBaseline: Boolean,
): CoreStress.Day {
    val (dayStart, dayEnd) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
    val nightFrom = selectedDate.minusDays(1).atTime(15, 0).atZone(zone).toEpochSecond()
    val mainNight = CoreRead.nights(nightFrom, dayEnd).maxByOrNull { it.endTs - it.startTs }
    val dayWorkouts = viewModel.workouts.value.filter {
        it.endTs >= dayStart && it.startTs <= dayEnd
    }
    val defaultStart = selectedDate.atTime(DaytimeStress.wakingStartHour, 0).atZone(zone).toEpochSecond()
    val windowStart = if (mainNight != null && mainNight.endTs in dayStart..dayEnd) {
        (mainNight.endTs + 900L).coerceIn(dayStart, dayEnd - 7_200L)
    } else {
        defaultStart
    }
    val windowEnd = selectedDate.atTime(DaytimeStress.wakingEndHour, 0).atZone(zone).toEpochSecond()
        .coerceAtLeast(windowStart + 3_600L)
    val timeline = ArrayList<DaytimeStress.HourPoint>()
    var ts = windowStart
    var idx = 0
    while (ts <= windowEnd - 1_800L) {
        val slotEnd = ts + 1_800L
        val localHour = Instant.ofEpochSecond(ts).atZone(zone).hour
        val inWorkout = dayWorkouts.any { it.startTs < slotEnd && it.endTs > ts }
        val inPostShadow = !inWorkout && dayWorkouts.any { ts in it.endTs..(it.endTs + 1_800L) }
        val pt = when {
            inWorkout -> DaytimeStress.HourPoint(
                hour = localHour,
                startTs = ts,
                level = null,
                meanHr = 126.0,
                rmssd = null,
                maskedForActivity = true,
                maskReason = "workout",
            )
            inPostShadow -> DaytimeStress.HourPoint(
                hour = localHour,
                startTs = ts,
                level = null,
                meanHr = 88.0,
                rmssd = null,
                maskedForActivity = true,
                maskReason = "post_workout_shadow",
            )
            else -> {
                val wave = 1.25 + 0.55 * sin(idx * 0.42) + 0.25 * sin(idx * 0.95)
                val lvl = wave.coerceIn(0.4, 2.35)
                DaytimeStress.HourPoint(
                    hour = localHour,
                    startTs = ts,
                    level = lvl,
                    meanHr = (66.0 + lvl * 7.5),
                    rmssd = (56.0 - lvl * 11.0).coerceAtLeast(18.0),
                    maskedForActivity = false,
                    maskReason = null,
                )
            }
        }
        timeline.add(pt)
        ts += 1_800L
        idx++
    }
    val hours = timeline.filterIndexed { i, _ -> i % 2 == 0 }
    val scored = hours.filter { it.level != null }
    val mean = scored.takeIf { it.isNotEmpty() }?.mapNotNull { it.level }?.average()
    val peak = scored.maxByOrNull { it.level ?: 0.0 }
    val highMin = scored.count { (it.level ?: 0.0) >= DaytimeStress.highBandFloor } * 60
    val maskedHrs = hours.count { it.maskedForActivity }
    return CoreStress.Day(
        result = DaytimeStress.Result(
            hours = hours,
            sustainedHigh = false,
            sustainedRun = 0,
            dayMean = mean,
            peak = peak,
            activityMaskedHours = maskedHrs,
            highStressMinutes = highMin,
            hrOnlyFallback = false,
            timeline = timeline,
        ),
        usesPersonalBaseline = personalBaseline,
        windowStartTs = windowStart,
        windowEndTs = windowEnd,
        windowSource = if (mainNight != null) "sleep_anchored" else "fallback",
        densityMode = "30s_banked",
    )
}
