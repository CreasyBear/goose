package com.noop.ui.goose

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.BuildConfig
import com.noop.analytics.WorkoutSport
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.GpxTrackPoint
import com.noop.biohack.HrRrSample
import com.noop.biohack.SailingSessionReport
import com.noop.biohack.SailingTelemetryEngine
import com.noop.core.CoreAnalysis
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingReports
import com.noop.core.CoreTrainingSession
import com.noop.core.CoreWorkoutEffort
import com.noop.core.runCatchingCancellable
import com.noop.data.DailyMetric
import com.noop.data.DemoSeeder
import com.noop.data.WorkoutRow
import com.noop.ingest.HealthConnectWriter
import com.noop.location.RoutePointStore
import com.noop.prefs.ProfileStore
import com.noop.prefs.UnitPrefs
import com.noop.ui.ActiveWorkoutClock
import com.noop.ui.ActivitySubmission
import com.noop.ui.AppViewModel
import com.noop.ui.UnitFormatter
import com.noop.ui.WorkoutEditing
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Native Goose Core-6 Workout flows (`SM-18`):
 * - [GooseStartWorkoutSheet] — sport picker + live session start (backed by `ActiveWorkoutStore`)
 * - [GooseLiveWorkoutScreen] — live BPM, 5 HR zone bar, elapsed timer, live strain, end/discard
 * - [GooseManualWorkoutSheet] — add/edit past workout with optional RPE `1..10` for strength-lifting
 * - [GooseWorkoutDetailScreen] — native Layer B HR trace with off-wrist gap breaks, 5 zones, RPE edit & delete
 *
 * Strictly zero Forge or Classic bounces; zero raw hex literals.
 */

private val QUICK_SPORT_NAMES = listOf(
    "Running",
    "Strength Training",
    "Cycling",
    "Walking",
    "HIIT",
    "Rowing",
    "Swimming",
    "Sailing",
    "Yoga",
    "Hiking",
)

internal fun isStrengthSportName(sportName: String): Boolean {
    val s = sportName.lowercase()
    return s.contains("strength") || s.contains("weight") || s.contains("lift") ||
        s.contains("functional") || s.contains("crossfit")
}

// =============================================================================
// 1. NATIVE START WORKOUT SHEET
// =============================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GooseStartWorkoutSheet(
    viewModel: AppViewModel,
    onDismiss: () -> Unit,
    onStarted: () -> Unit,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    val tokens = GooseTheme.tokens
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val sports = remember {
        val quick = QUICK_SPORT_NAMES.mapNotNull { q ->
            WorkoutSport.all.firstOrNull { it.name.equals(q, ignoreCase = true) }
        }
        val rest = WorkoutSport.all.filter { it !in quick }
        quick + rest
    }
    var selectedSport by remember { mutableStateOf(sports.firstOrNull() ?: WorkoutSport.default) }
    var gpsEnabled by remember { mutableStateOf(false) }
    var targetZone by remember { mutableStateOf<Int?>(null) }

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
            Text(
                text = "START LIVE SESSION",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = selectedSport.name,
                style = GooseType.EditorialTitle,
            )
            Spacer(Modifier.height(14.dp))

            // Scrollable sport chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                sports.take(16).forEach { sport ->
                    val active = sport.name == selectedSport.name
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (active) tokens.surfaceActionPrimary else tokens.surfaceElevated)
                            .border(
                                0.5.dp,
                                if (active) tokens.surfaceActionPrimary else tokens.borderGridRule,
                                RoundedCornerShape(8.dp),
                            )
                            .goosePressable(pressedScale = 0.96f, role = Role.RadioButton) {
                                selectedSport = sport
                                if (!sport.isDistanceSport) gpsEnabled = false
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = sport.name,
                            style = GooseType.MonoLabel.copy(
                                fontSize = 10.sp,
                                color = if (active) tokens.contentOnActionPrimary else tokens.contentPrimary,
                            ),
                            maxLines = 1,
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            GooseHairlineDivider()

            // Optional target HR zone selector (Z1..Z5)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("TARGET ZONE", style = GooseType.MonoLabel.copy(color = tokens.contentSecondary))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (1..5).forEach { z ->
                        val active = targetZone == z
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) tokens.zoneColors[z - 1] else tokens.surfaceElevated)
                                .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(8.dp))
                                .goosePressable(pressedScale = 0.95f) {
                                    targetZone = if (active) null else z
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Z$z",
                                style = GooseType.MonoLabel.copy(
                                    fontSize = 10.sp,
                                    color = if (active) tokens.contentOnPrimarySurface else tokens.contentSecondary,
                                ),
                            )
                        }
                    }
                }
            }

            if (selectedSport.isDistanceSport) {
                GooseHairlineDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("GPS Route Tracking", style = GooseType.CardTitle.copy(fontSize = 14.sp))
                        Text("On-device distance & pace", style = GooseType.MonoCaption)
                    }
                    Switch(
                        checked = gpsEnabled,
                        onCheckedChange = { gpsEnabled = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = tokens.signalStrain,
                            checkedTrackColor = tokens.signalStrain.copy(alpha = 0.28f),
                            uncheckedThumbColor = tokens.contentSecondary,
                            uncheckedTrackColor = tokens.surfaceElevated,
                        ),
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GooseGhostButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                GoosePrimaryButton(
                    text = "Start Session",
                    icon = Icons.Rounded.PlayArrow,
                    onClick = {
                        viewModel.startWorkout(
                            sport = selectedSport,
                            gpsEnabled = gpsEnabled,
                            targetZone = targetZone,
                        )
                        onStarted()
                    },
                    modifier = Modifier.weight(1.4f),
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

// =============================================================================
// 2. NATIVE LIVE WORKOUT SCREEN (LAYER B INSTRUMENT)
// =============================================================================

internal fun shouldStreamLiveWorkoutRealtimeHr(active: AppViewModel.ActiveWorkout?): Boolean =
    active != null && active.pausedAtMs == null

internal suspend fun observeLiveWorkoutRealtimeHr(
    lifecycle: Lifecycle,
    shouldStream: Boolean,
    onRequest: () -> Unit,
    onRelease: () -> Unit,
) {
    if (!shouldStream) return
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        onRequest()
        try {
            awaitCancellation()
        } finally {
            onRelease()
        }
    }
}

@Composable
fun GooseLiveWorkoutScreen(
    viewModel: AppViewModel,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val active by viewModel.activeWorkout.collectAsStateWithLifecycle()
    val live by viewModel.live.collectAsStateWithLifecycle()
    val bpm by viewModel.bpm.collectAsStateWithLifecycle()
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()
    var confirmDiscard by remember { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    val shouldStreamHr = shouldStreamLiveWorkoutRealtimeHr(active)
    LaunchedEffect(viewModel, lifecycleOwner, shouldStreamHr) {
        observeLiveWorkoutRealtimeHr(
            lifecycle = lifecycleOwner.lifecycle,
            shouldStream = shouldStreamHr,
            onRequest = viewModel::requestRealtimeHr,
            onRelease = viewModel::releaseRealtimeHr,
        )
    }

    val maxHr = remember {
        runCatching { ProfileStore.from(context.applicationContext).hrMax }.getOrDefault(190)
    }
    val distanceUnitSystem = remember(context) { UnitPrefs.distanceSystem(context) }
    val liveRestingHr = remember(recentDays) {
        recentDays.lastOrNull { d -> d.restingHr?.let { it in 30..120 } == true }?.restingHr?.toDouble()
    }
    val liveZoneModel = remember(maxHr, liveRestingHr) {
        GooseWorkoutHrMath.zoneModelFor(
            effort = null,
            fallbackMaxHr = maxHr,
            fallbackRestingHr = liveRestingHr,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        val current = active
        val statusSubtitle = when {
            current?.autoPaused == true -> "AUTO-PAUSED · MOVEMENT STANDBY"
            current?.pausedAtMs != null -> "PAUSED · DURABLE SESSION"
            else -> "RECORDING · LOCAL BLE"
        }
        GooseSubpageHeader(
            title = current?.sport?.name ?: "Live Session",
            subtitle = statusSubtitle,
            onBack = onClose,
            instrumentMode = true,
        )

        if (current == null) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                GooseEmptyState(
                    title = "No active workout",
                    reason = "Session ended or not started",
                    actionLabel = "CLOSE",
                    onAction = onClose,
                )
            }
            return
        }

        val liveBpm = bpm ?: live.heartRate ?: current.samples.lastOrNull()?.bpm
        val liveZoneNum = liveBpm?.let { GooseWorkoutHrMath.zoneForBpm(it.toDouble(), liveZoneModel) }
        val liveIntensityTag = liveBpm?.let { GooseWorkoutHrMath.intensityTag(it.toDouble(), liveZoneModel) }
        val zoneColor = liveZoneNum?.let { tokens.zoneColors.getOrElse(it - 1) { tokens.signalStrain } }
            ?: tokens.contentSecondary
        val liveStrain0To21 = GooseLogic.effortToWhoopStrain(current.liveStrain) ?: 0.0

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            GooseInstrumentPanel(
                title = if (current.autoPaused) "CARDIAC TELEMETRY · AUTO-PAUSED" else "REAL-TIME CARDIAC TELEMETRY",
                trailing = liveIntensityTag ?: "AWAITING HR",
                trailingColor = if (liveBpm != null) zoneColor else tokens.contentTertiary,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = liveBpm?.toString() ?: "—",
                            style = GooseType.MonoHero.copy(fontSize = 56.sp, lineHeight = 60.sp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "BPM",
                            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                            modifier = Modifier.padding(bottom = 10.dp),
                        )
                    }
                    LiveWorkoutElapsedClock(
                        startMs = current.startMs,
                        pausedAtMs = current.pausedAtMs,
                        pausedDurationMs = current.pausedDurationMs,
                        autoPaused = current.autoPaused,
                    )
                }
                Spacer(Modifier.height(14.dp))
                // 5-Zone live bar (%HRR-aligned via GooseWorkoutHrMath.zoneForBpm)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    (0..4).forEach { z ->
                        val activeZone = liveZoneNum == (z + 1)
                        Column(
                            modifier = Modifier.weight(1f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(if (activeZone) 10.dp else 6.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(
                                        if (activeZone) tokens.zoneColors[z]
                                        else tokens.zoneColors[z].copy(alpha = 0.24f),
                                    ),
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "Z${z + 1}",
                                style = GooseType.MonoCaption.copy(
                                    fontSize = 9.sp,
                                    color = if (activeZone) tokens.contentPrimary else tokens.contentTertiary,
                                ),
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            GooseInstrumentPanel(
                title = "SESSION LOAD",
                trailing = "STR ${GooseLogic.formatStrain(liveStrain0To21)} / 21",
                trailingColor = tokens.signalStrain,
            ) {
                GooseMicroTickBar(
                    fraction = (liveStrain0To21 / 21.0).toFloat(),
                    accent = tokens.signalStrain,
                    segments = 20,
                    height = 14.dp,
                )
                Spacer(Modifier.height(12.dp))
                GooseInstrumentKvRow(
                    key = "AVERAGE HR",
                    value = if (current.avgHr > 0) "${current.avgHr} bpm" else "—",
                )
                GooseInstrumentKvRow(
                    key = "PEAK HR",
                    value = if (current.peakHr > 0) "${current.peakHr} bpm" else "—",
                )
                val hasPace = current.paceSecPerKm != null && current.paceSecPerKm.isFinite() && current.paceSecPerKm > 0.0
                GooseInstrumentKvRow(
                    key = "SAMPLES RECORDED",
                    value = "${current.samples.size}",
                    showRule = current.gpsEnabled || hasPace,
                )
                if (current.gpsEnabled) {
                    GooseInstrumentKvRow(
                        key = "DISTANCE",
                        value = UnitFormatter.distanceFromMeters(current.distanceM, distanceUnitSystem),
                        showRule = hasPace,
                    )
                }
                if (hasPace) {
                    GooseInstrumentKvRow(
                        key = "PACE",
                        value = UnitFormatter.paceFromSecPerKm(current.paceSecPerKm, distanceUnitSystem),
                        showRule = false,
                    )
                }
            }

            Spacer(Modifier.height(20.dp))

            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GooseGhostButton(
                        text = if (current.pausedAtMs != null) "Resume" else "Pause",
                        icon = if (current.pausedAtMs != null) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        onClick = { viewModel.toggleWorkoutPause() },
                        modifier = Modifier.weight(1f),
                    )
                    GoosePrimaryButton(
                        text = "End & Save",
                        icon = Icons.Rounded.Stop,
                        onClick = {
                            viewModel.endWorkout()
                            onClose()
                        },
                        modifier = Modifier.weight(1.3f),
                    )
                }
                Spacer(Modifier.height(10.dp))
                GooseGhostButton(
                    text = "Discard Session",
                    icon = Icons.Rounded.Delete,
                    accent = tokens.signalRecoveryLow,
                    onClick = { confirmDiscard = true },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(28.dp))
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            containerColor = tokens.surfaceSlab,
            titleContentColor = tokens.contentPrimary,
            textContentColor = tokens.contentSecondary,
            title = { Text("Discard live session?", style = GooseType.CardTitle) },
            text = { Text("Recorded samples from this workout will not be saved.", style = GooseType.Body) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDiscard = false
                        viewModel.discardWorkout()
                        onClose()
                    },
                ) {
                    Text("Discard", color = tokens.signalRecoveryLow, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) {
                    Text("Keep Recording", color = tokens.contentSecondary)
                }
            },
        )
    }
}

@Composable
private fun LiveWorkoutElapsedClock(
    startMs: Long,
    pausedAtMs: Long?,
    pausedDurationMs: Long,
    autoPaused: Boolean,
) {
    val tokens = GooseTheme.tokens
    val lifecycleOwner = LocalLifecycleOwner.current
    var nowMs by remember(startMs) { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(startMs, pausedAtMs, lifecycleOwner) {
        if (pausedAtMs != null) {
            nowMs = System.currentTimeMillis()
            return@LaunchedEffect
        }
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }

    val elapsedSec = ActiveWorkoutClock.activeElapsedSeconds(
        startMs = startMs,
        pausedAtMs = pausedAtMs,
        pausedDurationMs = pausedDurationMs,
        nowMs = nowMs,
    )
    val hh = elapsedSec / 3600
    val mm = (elapsedSec % 3600) / 60
    val ss = elapsedSec % 60
    val timerText = if (hh > 0) "%d:%02d:%02d".format(hh, mm, ss) else "%02d:%02d".format(mm, ss)

    Column(horizontalAlignment = Alignment.End) {
        Text(
            text = if (autoPaused) "AUTO-PAUSED" else "ELAPSED",
            style = GooseType.MonoLabel.copy(
                color = if (autoPaused) tokens.signalWarning else tokens.contentTertiary,
            ),
        )
        Text(timerText, style = GooseType.MonoMetric.copy(fontSize = 24.sp))
    }
}

// =============================================================================
// 3. NATIVE MANUAL WORKOUT SHEET (ADD / EDIT + OPTIONAL RPE 1..10)
// =============================================================================

internal data class WorkoutSpan(val start: Long, val end: Long) {
    constructor(row: WorkoutRow) : this(row.startTs, row.endTs)
    val seconds get() = end - start
    fun shift(minutes: Int) = WorkoutSpan(start + minutes * 60L, end + minutes * 60L)
    fun resize(minutes: Int) = copy(end = start + (seconds + minutes * 60L).coerceIn(300L, 480 * 60L))
}

internal class WorkoutDraft(initialSport: String, initialSpan: WorkoutSpan) {
    var sport by mutableStateOf(initialSport)
    var span by mutableStateOf(initialSpan)
    var validationError by mutableStateOf<String?>(null)
    val submission = ActivitySubmission()
}

@Composable
internal fun rememberWorkoutDraft(suggestionId: String?, editing: WorkoutRow?, date: LocalDate, defaultSport: String): WorkoutDraft =
    remember(suggestionId ?: editing, if (suggestionId == null) date else null) {
        val span = if (suggestionId != null) WorkoutSpan(requireNotNull(editing)) else {
            val zone = ZoneId.systemDefault()
            val now = Instant.now().atZone(zone)
            val initial = editing?.let { Instant.ofEpochSecond(it.startTs).atZone(zone) }
                ?: if (date == now.toLocalDate()) now.minusMinutes(60) else date.atTime(17, 0).atZone(zone)
            val start = initial.withMinute(initial.minute / 5 * 5).withSecond(0).toEpochSecond()
            val minutes = editing?.let { WorkoutEditing.spanDurationMin(it.startTs, it.endTs).coerceIn(5, 360) } ?: 45
            WorkoutSpan(start, start + minutes * 60L)
        }
        WorkoutDraft(editing?.let { WorkoutEditing.displaySport(it.sport) } ?: defaultSport, span)
    }

internal suspend fun executeManualWorkoutSave(
    workout: WorkoutRow,
    replacing: WorkoutRow?,
    dayIso: String,
    replacingDayIso: String? = null,
    initialRpe: Int? = null,
    selectedRpe: Int? = null,
    existingSessionId: String? = null,
    coreAvailable: Boolean,
    hcWritebackEnabled: Boolean,
    persistWorkout: suspend () -> Unit,
    readDismissedSpans: suspend () -> List<String> = { emptyList() },
    rateSession: suspend (sessionId: String, rpe: Double?, remove: Boolean, dismissed: List<String>) -> Unit,
    rescoreDay: suspend (String) -> Unit,
    noteDataChanged: () -> Unit,
    reloadWorkouts: () -> Unit,
    syncHealthConnect: suspend () -> Unit = {},
) {
    persistWorkout()
    if (coreAvailable) {
        val newSessionId = GooseTrainingSessionResolver.manualEnvelopeId(
            startTs = workout.startTs,
            rawSport = workout.sport,
            source = workout.source.ifBlank { "manual" },
        )
        val oldSessionId = replacing?.let { rep ->
            existingSessionId?.takeIf { it.isNotBlank() }
                ?: GooseTrainingSessionResolver.manualEnvelopeId(
                    startTs = rep.startTs,
                    rawSport = rep.sport,
                    source = rep.source.ifBlank { "manual" },
                )
        }
        if (selectedRpe != null) {
            val dismissed = readDismissedSpans()
            if (oldSessionId != null && oldSessionId != newSessionId && initialRpe != null) {
                rateSession(oldSessionId, null, true, dismissed)
            }
            rateSession(newSessionId, selectedRpe.toDouble(), false, dismissed)
        } else if (initialRpe != null) {
            val dismissed = readDismissedSpans()
            rateSession(oldSessionId ?: newSessionId, null, true, dismissed)
        }
    }
    rescoreDay(dayIso)
    if (replacingDayIso != null && replacingDayIso != dayIso) {
        rescoreDay(replacingDayIso)
    }
    noteDataChanged()
    reloadWorkouts()
    if (hcWritebackEnabled) {
        syncHealthConnect()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GooseManualWorkoutSheet(
    selectedDate: LocalDate,
    editing: WorkoutRow? = null,
    viewModel: AppViewModel,
    suggestionId: String? = null,
    onConfirmSuggestion: (suspend (WorkoutRow) -> com.noop.core.ActivitySuggestions.Outcome)? = null,
    initialRpe: Int? = null,
    existingSessionId: String? = null,
    onSaved: ((WorkoutRow, Int?) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val zone = ZoneId.systemDefault()
    val sports = remember {
        val quick = QUICK_SPORT_NAMES.mapNotNull { q ->
            WorkoutSport.all.firstOrNull { it.name.equals(q, ignoreCase = true) }
        }
        val rest = WorkoutSport.all.filter { it !in quick }
        quick + rest
    }
    val draft = rememberWorkoutDraft(suggestionId, editing, selectedDate, sports.first().name)
    val submission = draft.submission
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true,
        confirmValueChange = { it != androidx.compose.material3.SheetValue.Hidden || !submission.busy })

    var selectedRpe by remember(editing, initialRpe) { mutableStateOf(initialRpe) }
    val baseDate = Instant.ofEpochSecond(draft.span.start).atZone(zone).toLocalDate()

    ModalBottomSheet(
        onDismissRequest = { if (!submission.busy) onDismiss() },
        sheetState = sheetState,
        containerColor = tokens.surfaceSlab,
        contentColor = tokens.contentPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 6.dp),
        ) {
            Text(
                text = if (editing != null) "EDIT ACTIVITY · $baseDate" else "ADD PAST ACTIVITY · $baseDate",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Spacer(Modifier.height(4.dp))
            Text(draft.sport, style = GooseType.EditorialTitle)
            Spacer(Modifier.height(12.dp))

            // Sport picker
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                sports.take(16).forEach { s ->
                    val active = s.name.equals(draft.sport, ignoreCase = true)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (active) tokens.surfaceActionPrimary else tokens.surfaceElevated)
                            .border(
                                0.5.dp,
                                if (active) tokens.surfaceActionPrimary else tokens.borderGridRule,
                                RoundedCornerShape(8.dp),
                            )
                            .goosePressable(enabled = !submission.busy, pressedScale = 0.96f) { draft.sport = s.name }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = s.name,
                            style = GooseType.MonoLabel.copy(
                                fontSize = 10.sp,
                                color = if (active) tokens.contentOnActionPrimary else tokens.contentPrimary,
                            ),
                            maxLines = 1,
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            GooseHairlineDivider()

            // Start time & duration steppers
            GooseTimeStepperRow(
                label = "START TIME",
                valueText = GooseLogic.formatEpochTime(draft.span.start),
                onMinus = { if (!submission.busy) draft.span = draft.span.shift(-15) },
                onPlus = { if (!submission.busy) draft.span = draft.span.shift(15) },
            )
            GooseHairlineDivider()
            GooseTimeStepperRow(
                label = "DURATION",
                valueText = GooseLogic.formatDurationMinutes(draft.span.seconds / 60.0),
                onMinus = { if (!submission.busy) draft.span = draft.span.resize(-5) },
                onPlus = { if (!submission.busy) draft.span = draft.span.resize(5) },
            )
            GooseHairlineDivider()

            // Ratings attach to a stored workout.
            if (onConfirmSuggestion == null) Column(modifier = Modifier.padding(vertical = 12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (isStrengthSportName(draft.sport)) "SESSION RPE (STRENGTH LOAD)" else "SESSION RPE (OPTIONAL)",
                        style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                    )
                    Text(
                        text = selectedRpe?.let { "$it / 10" } ?: "UNSET",
                        style = GooseType.MonoValue.copy(color = tokens.signalStrain),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    (1..10).forEach { rpe ->
                        val active = selectedRpe == rpe
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(32.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (active) tokens.signalStrain else tokens.surfaceElevated)
                                .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(6.dp))
                                .goosePressable(pressedScale = 0.94f) {
                                    selectedRpe = if (active) null else rpe
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = rpe.toString(),
                                style = GooseType.MonoCaption.copy(
                                    fontSize = 10.sp,
                                    color = if (active) tokens.contentOnPrimarySurface else tokens.contentPrimary,
                                ),
                            )
                        }
                    }
                }
            }

            (draft.validationError ?: submission.error)?.let { err ->
                Spacer(Modifier.height(6.dp))
                Text(err, style = GooseType.MonoCaption.copy(color = tokens.signalWarning))
            }

            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GooseGhostButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    enabled = !submission.busy,
                    modifier = Modifier.weight(1f),
                )
                GoosePrimaryButton(
                    text = if (submission.busy) "Saving…" else if (editing != null) "Save Changes" else "Save Activity",
                    enabled = !submission.busy,
                    onClick = {
                        val nowSec = System.currentTimeMillis() / 1000L
                        val built = WorkoutEditing.buildManualRowFromSpan(
                            deviceId = viewModel.activeStrapId,
                            startSeconds = draft.span.start,
                            endSeconds = draft.span.end,
                            sport = draft.sport,
                            avgHr = editing?.avgHr,
                            energyKcal = editing?.energyKcal,
                            nowSeconds = nowSec,
                            distanceM = editing?.distanceM,
                        )
                        if (built == null) {
                            draft.validationError = "End time must be in the past and at least 1 minute after start."
                            return@GoosePrimaryButton
                        }
                        val preserved = WorkoutEditing.preservingCaptured(built, editing)
                        if (onConfirmSuggestion != null) {
                            draft.validationError = null
                            scope.launch { submission.submit(onDismiss) { onConfirmSuggestion(preserved) } }
                            return@GoosePrimaryButton
                        }
                        val replacing = WorkoutEditing.replacingRowFor(editing, isCopy = false)
                        val rpeVal = selectedRpe
                        val dayIso = baseDate.toString()
                        val replacingDayIso = replacing?.let {
                            Instant.ofEpochSecond(it.startTs).atZone(zone).toLocalDate().toString()
                        }
                        val appCtx = context.applicationContext
                        draft.validationError = null
                        scope.launch {
                            submission.submit(onDismiss) {
                                withContext(NonCancellable + Dispatchers.IO) {
                                    executeManualWorkoutSave(
                                        workout = preserved,
                                        replacing = replacing,
                                        dayIso = dayIso,
                                        replacingDayIso = replacingDayIso,
                                        initialRpe = initialRpe,
                                        selectedRpe = rpeVal,
                                        existingSessionId = existingSessionId,
                                        coreAvailable = CoreReaderState.coreAvailable,
                                        hcWritebackEnabled = viewModel.hcWriteback.value,
                                        persistWorkout = {
                                            runCatchingCancellable {
                                                viewModel.repo.saveManualWorkout(preserved, replacing)
                                            }
                                        },
                                        readDismissedSpans = {
                                            runCatchingCancellable {
                                                viewModel.repo.dismissedDetectedUnion(viewModel.activeStrapId)
                                                    .map { "${it.startTs}:${it.endTs}" }
                                            }.getOrNull().orEmpty()
                                        },
                                        rateSession = { sessionId, rpeDouble, remove, dismissed ->
                                            CoreTrainingSession.rate(
                                                id = sessionId,
                                                rpe = rpeDouble,
                                                remove = remove,
                                                dismissed = dismissed,
                                            )
                                        },
                                        rescoreDay = { targetDay ->
                                            viewModel.rescoreAfterEdit(targetDay)
                                        },
                                        noteDataChanged = CoreReaderState::noteDataChanged,
                                        reloadWorkouts = viewModel::loadWorkouts,
                                        syncHealthConnect = {
                                            runCatchingCancellable {
                                                replacing?.let { HealthConnectWriter.deleteExercise(appCtx, it.startTs) }
                                                HealthConnectWriter.writeExercise(
                                                    appCtx,
                                                    preserved,
                                                    WorkoutSport.exerciseTypeForName(preserved.sport),
                                                )
                                            }
                                        },
                                    )
                                }
                                onSaved?.invoke(preserved, rpeVal)
                                com.noop.core.ActivitySuggestions.Outcome.Saved
                            }
                        }
                    },
                    modifier = Modifier.weight(1.3f),
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
internal fun GooseTimeStepperRow(
    label: String,
    valueText: String,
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
        Text(label, style = GooseType.MonoLabel.copy(color = tokens.contentSecondary))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(tokens.surfaceElevated)
                    .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(8.dp))
                    .goosePressable(pressedScale = 0.94f, onClick = onMinus),
                contentAlignment = Alignment.Center,
            ) {
                Text("−", style = GooseType.MonoValue.copy(fontSize = 16.sp))
            }
            Text(
                text = valueText,
                style = GooseType.MonoValue.copy(fontSize = 14.sp),
                modifier = Modifier.width(84.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(tokens.surfaceElevated)
                    .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(8.dp))
                    .goosePressable(pressedScale = 0.94f, onClick = onPlus),
                contentAlignment = Alignment.Center,
            ) {
                Text("+", style = GooseType.MonoValue.copy(fontSize = 16.sp))
            }
        }
    }
}

// =============================================================================
// 4. NATIVE WORKOUT DETAIL SCREEN (LAYER B HR TRACE + 5 ZONES + RPE + DELETE)
// =============================================================================

private data class WorkoutDetailLoaded(
    val resolvedSessionId: String = "",
    val dismissedWorkouts: List<String> = emptyList(),
    val hrSamples: List<TimedDatum> = emptyList(),
    val hrGrainTag: String = "5 MIN MEAN",
    val workoutEffort: CoreWorkoutEffort.WorkoutEffort? = null,
    val sessionDetail: CoreTrainingSession.Output? = null,
    val strengthReport: CoreTrainingReports.Strength? = null,
    val trainingSnapshot: CoreTraining.Snapshot? = null,
    val sportBounceBack: SportBounceBackProfile? = null,
    val sessionBounceComparison: SessionBounceBackComparison? = null,
    val routeTrack: List<TimedRoutePoint> = emptyList(),
    val sailingReport: SailingSessionReport? = null,
)

internal data class WorkoutRollingContext(
    val loaded: Boolean = false,
    val workoutsCount: Int = -1,
    val workoutsSignature: Long = 0L,
    val recentDaysCount: Int = -1,
    val dismissedWorkouts: List<String> = emptyList(),
    val strengthReport: CoreTrainingReports.Strength? = null,
    val trainingSnapshot: CoreTraining.Snapshot? = null,
    val bounceSummary: SportBounceBackSummary = SportBounceBackSummary(null, 0, null, emptyList()),
    val bounceDailyByDay: Map<String, DailyRecoverySample> = emptyMap(),
)

internal fun shouldReloadWorkoutRollingContext(
    alreadyLoaded: Boolean,
    coreRevision: Long,
    localRpeMutationRevision: Long,
    inFlightLocalRpeMutations: Int = 0,
    previousWorkoutsCount: Int,
    currentWorkoutsCount: Int,
    previousWorkoutsSignature: Long = 0L,
    currentWorkoutsSignature: Long = 0L,
    previousRecentDaysCount: Int,
    currentRecentDaysCount: Int,
): Boolean {
    if (!alreadyLoaded) return true
    if (
        previousWorkoutsCount != currentWorkoutsCount ||
        previousWorkoutsSignature != currentWorkoutsSignature ||
        previousRecentDaysCount != currentRecentDaysCount
    ) {
        return true
    }
    if (inFlightLocalRpeMutations > 0 || coreRevision == localRpeMutationRevision) return false
    return true
}

internal suspend fun submitWorkoutRpeMutation(
    sessionId: String,
    rpe: Int?,
    dayIso: String,
    dismissedWorkouts: List<String>,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    rateSession: (id: String, rpe: Double?, remove: Boolean, dismissed: List<String>) -> Boolean = CoreTrainingSession::rate,
    rescoreDay: (day: String) -> Boolean = { day -> CoreAnalysis.rescoreAfterEdit(day) },
    noteDataChanged: () -> Unit = CoreReaderState::noteDataChanged,
    readDataRevision: () -> Long = { CoreReaderState.dataRevision.value },
    onMutationStartOnCaller: () -> Unit,
    onMutationSettledOnCaller: (latestRevision: Long?) -> Unit,
) {
    onMutationStartOnCaller()
    var settledRevision: Long? = null
    try {
        settledRevision = withContext(ioDispatcher) {
            rateSession(sessionId, rpe?.toDouble(), rpe == null, dismissedWorkouts)
            val rescored = rescoreDay(dayIso)
            if (!rescored) {
                noteDataChanged()
            }
            readDataRevision()
        }
    } finally {
        onMutationSettledOnCaller(settledRevision)
    }
}

private suspend fun loadWorkoutRollingContextOffMain(
    context: android.content.Context,
    viewModel: AppViewModel,
    workout: WorkoutRow,
    allWorkouts: List<WorkoutRow>,
    workoutsSignature: Long,
    recentDays: List<DailyMetric>,
    zone: ZoneId,
): WorkoutRollingContext = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val dismissed = runCatchingCancellable {
        viewModel.repo.dismissedDetectedUnion(viewModel.activeStrapId)
            .map { "${it.startTs}:${it.endTs}" }
    }.getOrNull().orEmpty()

    val likelyStrength = isStrengthSportName(workout.sport) ||
        workout.source.equals("lifting", ignoreCase = true) ||
        workout.source.equals("hevy", ignoreCase = true)

    val strengthReport = if (CoreReaderState.coreAvailable && likelyStrength) {
        runCatchingCancellable {
            CoreTrainingReports.strength(days = 120, dismissedWorkouts = dismissed)
        }.getOrNull()
    } else null

    val trainingSnapshot = if (CoreReaderState.coreAvailable && likelyStrength) {
        runCatchingCancellable {
            CoreTraining.snapshot(dismissedWorkouts = dismissed, days = 120)
        }.getOrNull()
    } else null

    val workoutListForCost = if (allWorkouts.isNotEmpty()) allWorkouts else listOf(workout)
    val (bounceSummary, bounceDailyMap) = loadSportBounceBackSnapshotOffMain(
        workouts = workoutListForCost,
        recentDays = recentDays,
        anchorDate = LocalDate.now(zone),
        zone = zone,
    )
    WorkoutRollingContext(
        loaded = true,
        workoutsCount = allWorkouts.size,
        workoutsSignature = workoutsSignature,
        recentDaysCount = recentDays.size,
        dismissedWorkouts = dismissed,
        strengthReport = strengthReport,
        trainingSnapshot = trainingSnapshot,
        bounceSummary = bounceSummary,
        bounceDailyByDay = bounceDailyMap,
    )
}

private suspend fun loadWorkoutDetailOffMain(
    context: android.content.Context,
    viewModel: AppViewModel,
    workout: WorkoutRow,
    rolling: WorkoutRollingContext,
    workoutDate: LocalDate,
    zone: ZoneId,
    fallbackMaxHr: Int,
    fallbackRestingHr: Double?,
    authoritativeStop: Boolean,
): WorkoutDetailLoaded = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val durS = (workout.endTs - workout.startTs).coerceAtLeast(60L)
    val bucketS = GooseWorkoutHrMath.bucketSecondsForDuration(durS)
    val tailEndTs = workout.endTs + 120L

    val dismissed = if (rolling.loaded) {
        rolling.dismissedWorkouts
    } else {
        runCatchingCancellable {
            viewModel.repo.dismissedDetectedUnion(viewModel.activeStrapId)
                .map { "${it.startTs}:${it.endTs}" }
        }.getOrNull().orEmpty()
    }

    val effort = if (CoreReaderState.coreAvailable) {
        runCatchingCancellable {
            CoreWorkoutEffort.readWorkout(
                context = context,
                start = workout.startTs,
                end = workout.endTs,
                source = workout.source,
                deviceId = workout.deviceId,
                sport = workout.sport,
                isAuthoritativeCessation = authoritativeStop,
            )
        }.getOrNull()
    } else null

    val resolvedZoneModel = GooseWorkoutHrMath.zoneModelFor(
        effort = effort?.effort,
        fallbackMaxHr = fallbackMaxHr,
        fallbackRestingHr = fallbackRestingHr,
    )
    val zoneEdges = workoutZoneBpmEdges(resolvedZoneModel)

    var strengthReport = rolling.strengthReport
    val candidateIds = GooseTrainingSessionResolver.candidateSessionIds(
        workout = workout,
        recentStrengthSessions = strengthReport?.recentSessions.orEmpty(),
    )

    var detail: CoreTrainingSession.Output? = null
    if (CoreReaderState.coreAvailable) {
        for (candId in candidateIds) {
            val hit = runCatchingCancellable {
                CoreTrainingSession.read(candId, resolvedZoneModel.maxHr, zoneEdges, dismissed)
            }.getOrNull()
            if (hit != null) {
                detail = hit
                break
            }
        }
    }

    if (CoreReaderState.coreAvailable && detail?.groups?.isNotEmpty() == true && strengthReport == null) {
        strengthReport = runCatchingCancellable {
            CoreTrainingReports.strength(days = 120, dismissedWorkouts = dismissed)
        }.getOrNull()
    }
    val trainingSnapshot = rolling.trainingSnapshot ?: if (CoreReaderState.coreAvailable && detail?.groups?.isNotEmpty() == true) {
        runCatchingCancellable {
            CoreTraining.snapshot(dismissedWorkouts = dismissed, days = 120)
        }.getOrNull()
    } else null

    val resolvedSessionId = detail?.canonicalId
        ?: detail?.id
        ?: candidateIds.firstOrNull()
        ?: GooseTrainingSessionResolver.manualEnvelopeId(
            startTs = workout.startTs,
            rawSport = workout.sport,
            source = workout.source.ifBlank { "manual" },
        )

    // Prefer CoreTrainingSession fine HR + hrBucketsUnion +120s post-workout tail; fall back honestly to 5 MIN MEAN
    val tailBuckets = runCatchingCancellable {
        viewModel.repo.hrBucketsUnion(viewModel.activeStrapId, workout.endTs, tailEndTs, bucketS)
    }.getOrNull().orEmpty()
    val detailHr = detail?.heartRate.orEmpty()
    val (resolvedHr, resolvedGrain) = if (detailHr.isNotEmpty()) {
        val merged = (detailHr.map { TimedDatum(it.ts, it.bpm) } +
            tailBuckets.filter { it.bucket > workout.endTs }.map { TimedDatum(it.bucket, it.avgBpm) })
            .distinctBy { it.ts }
            .sortedBy { it.ts }
        merged to "${detail?.bucketSeconds ?: bucketS}S BUCKETS"
    } else {
        val repoBuckets = runCatchingCancellable {
            viewModel.repo.hrBucketsUnion(viewModel.activeStrapId, workout.startTs, tailEndTs, bucketS)
        }.getOrNull().orEmpty()
        if (repoBuckets.isNotEmpty()) {
            repoBuckets.map { TimedDatum(it.bucket, it.avgBpm) } to "${bucketS}S BUCKETS"
        } else {
            val coreHr = CoreRead.heartRate(workout.startTs, tailEndTs)
            if (coreHr.isEmpty() && BuildConfig.ENABLE_DEMO && !viewModel.live.value.connected) {
                DemoSeeder.buildAlignedDemoHeartRateForDay(
                    date = workoutDate,
                    zone = zone,
                    rhr = null,
                    night = null,
                    workouts = listOf(workout),
                    stepSeconds = 60L,
                ).filter { it.ts in workout.startTs..tailEndTs }.map { TimedDatum(it.ts, it.bpm) } to "60S DEMO"
            } else {
                coreHr.map { TimedDatum(it.ts, it.bpm) } to "5 MIN MEAN"
            }
        }
    }

    val storedRoute = runCatchingCancellable {
        RoutePointStore.load(context, workout.startTs, workout.sport)
    }.getOrNull()
    val routeTrack = resolveRouteTrackPoints(
        routePoints = storedRoute,
        routePolyline = workout.routePolyline,
        startTs = workout.startTs,
        endTs = workout.endTs,
    )

    val sailingReport = if (workout.sport.equals("Sailing", ignoreCase = true)) {
        val hrRrSamples = resolvedHr.mapNotNull { pt ->
            if (pt.ts in workout.startTs..workout.endTs && pt.value != null && pt.value.isFinite()) {
                HrRrSample(pt.ts, pt.value)
            } else null
        }
        if (hrRrSamples.size >= 2) {
            runCatchingCancellable {
                SailingTelemetryEngine.analyze(
                    sessionId = resolvedSessionId,
                    title = WorkoutEditing.displaySport(workout.sport),
                    hrSamples = hrRrSamples,
                    gpxPoints = routeTrack.map { GpxTrackPoint(it.tsSec, it.lat, it.lon) },
                    maxHr = resolvedZoneModel.maxHr.roundToInt(),
                )
            }.getOrNull()
        } else null
    } else null

    val displaySport = WorkoutEditing.displaySport(workout.sport).trim()
    val sportProfile = rolling.bounceSummary.profiles.firstOrNull { it.sport.equals(displaySport, ignoreCase = true) }
    val sessionComp = if (rolling.loaded) {
        GooseSportBounceBackCalculator.evaluateSessionComparison(
            workoutDay = workoutDate.toString(),
            rawSport = workout.sport,
            summary = rolling.bounceSummary,
            dailyByDay = rolling.bounceDailyByDay,
        )
    } else null

    WorkoutDetailLoaded(
        resolvedSessionId = resolvedSessionId,
        dismissedWorkouts = dismissed,
        hrSamples = resolvedHr,
        hrGrainTag = resolvedGrain,
        workoutEffort = effort,
        sessionDetail = detail,
        strengthReport = strengthReport,
        trainingSnapshot = trainingSnapshot,
        sportBounceBack = sportProfile,
        sessionBounceComparison = sessionComp,
        routeTrack = routeTrack,
        sailingReport = sailingReport,
    )
}

private data class WorkoutDetailDerived(
    val maxHr: Int,
    val zoneBreakdown: GooseWorkoutHrMath.ResolvedZoneBreakdown,
    val hrrGeometry: GooseWorkoutHrMath.HrrMarkerGeometry,
    val datasetKey: DatasetKey,
)

@Composable
private fun rememberWorkoutDetailDerived(
    workout: WorkoutRow,
    loaded: WorkoutDetailLoaded,
    authoritativeStop: Boolean,
    fallbackMaxHr: Int,
    fallbackRestingHr: Double?,
    zone: ZoneId,
    coreRevision: Long,
): WorkoutDetailDerived {
    val effort = loaded.workoutEffort
    val hrSamples = loaded.hrSamples
    return remember(workout, effort, hrSamples, authoritativeStop, fallbackMaxHr, fallbackRestingHr, zone, coreRevision) {
        val maxHr = effort?.effort?.hrMax?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt() ?: fallbackMaxHr
        val trim = effort?.trim
        val activeWindow = if (trim != null && trim.trimmed && trim.end > trim.start) {
            EpochWindow(trim.start, trim.end)
        } else {
            EpochWindow(workout.startTs, maxOf(workout.startTs + 1L, workout.endTs))
        }
        val zoneBreakdown = GooseWorkoutHrMath.resolveZoneBreakdown(
            effort = effort?.effort,
            fallbackSamples = hrSamples,
            activeWindow = activeWindow,
            fallbackMaxHr = fallbackMaxHr,
            fallbackRestingHr = fallbackRestingHr,
        )
        val hrrGeometry = GooseWorkoutHrMath.buildHrrGeometry(
            activeStartTs = workout.startTs,
            cessationTs = workout.endTs,
            postTailS = 120L,
            isAuthoritativeCessation = authoritativeStop,
            hrr60Bpm = effort?.hrr60,
            hrrEndHr = effort?.hrrEndHr,
            refusal = effort?.hrrRefusalReason,
        )
        val datasetKey = DatasetKey(
            sourceIdentity = workout.deviceId.ifBlank { "workout" },
            metricKey = "workout_hr:${workout.sport}",
            windowKey = "${workout.startTs}:${workout.endTs}",
            zoneId = zone.id,
            revision = coreRevision,
        )
        WorkoutDetailDerived(maxHr, zoneBreakdown, hrrGeometry, datasetKey)
    }
}

private data class WorkoutDetailSnapshot(
    val rolling: WorkoutRollingContext = WorkoutRollingContext(),
    val loaded: WorkoutDetailLoaded = WorkoutDetailLoaded(),
    val pkLoad: WorkoutPkLoadResult = WorkoutPkLoadResult(),
)

private data class WorkoutDetailDisplay(
    val loaded: WorkoutDetailLoaded,
    val pkLoad: WorkoutPkLoadResult,
    val fallbackRestingHr: Double?,
)

@Composable
private fun rememberWorkoutDetailSnapshot(
    viewModel: AppViewModel,
    workout: WorkoutRow,
    workoutDate: LocalDate,
    zone: ZoneId,
    authoritativeStop: Boolean,
    fallbackMaxHr: Int,
    localRpeMutationRevision: Long,
    inFlightLocalRpeMutations: Int,
): WorkoutDetailDisplay {
    val context = LocalContext.current
    val inputs = rememberGooseSnapshotKeyInputs(viewModel).copy(zoneId = zone.id)
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val identity = GooseSnapshotIdentity(listOf(workouts, recentDays))
    val recentRhr = remember(identity) {
        recentDays.lastOrNull { d -> d.restingHr?.let { it in 30..120 } == true }?.restingHr?.toDouble()
    }
    val cacheKey = GooseSnapshotKeys.workout(
        inputs, workoutDate.toEpochDay(), com.noop.ui.logicalDayNow(zone).toEpochDay(),
        workout.deviceId, workout.source, workout.sport, workout.startTs, workout.endTs,
        "$authoritativeStop|$fallbackMaxHr|${LocalDate.now(zone)}|${ProfileStore.from(context).snapshotProfileVariant()}",
    )
    val cache = viewModel.gooseSnapshots
    var snapshot by key(cacheKey.args, authoritativeStop) {
        rememberGooseSnapshot<WorkoutDetailSnapshot>(cache, cacheKey, identity)
    }
    var previousRolling by remember(cacheKey.readerScope, workout.sport, workout.source) { mutableStateOf(WorkoutRollingContext()) }
    LaunchedEffect(cacheKey, identity) {
        cache.peek<WorkoutDetailSnapshot>(cacheKey, identity.inputs)?.takeIf { it.fresh }?.let {
            snapshot = it.value
            previousRolling = it.value.rolling
            return@LaunchedEffect
        }
        val startGeneration = BiohackMutationSignal.generation.value
        val result = coroutineScope {
            val pk = async {
                loadWorkoutPkContextOffMain(context, workout.startTs, workout.endTs, workoutDate, zone)
            }
            val signature = computeWorkoutsSignature(workouts)
            val rolling = if (shouldReloadWorkoutRollingContext(
                    alreadyLoaded = previousRolling.loaded,
                    coreRevision = inputs.coreRevision,
                    localRpeMutationRevision = localRpeMutationRevision,
                    inFlightLocalRpeMutations = inFlightLocalRpeMutations,
                    previousWorkoutsCount = previousRolling.workoutsCount,
                    currentWorkoutsCount = workouts.size,
                    previousWorkoutsSignature = previousRolling.workoutsSignature,
                    currentWorkoutsSignature = signature,
                    previousRecentDaysCount = previousRolling.recentDaysCount,
                    currentRecentDaysCount = recentDays.size,
                )
            ) loadWorkoutRollingContextOffMain(context, viewModel, workout, workouts, signature, recentDays, zone)
            else previousRolling
            val loaded = loadWorkoutDetailOffMain(
                context, viewModel, workout, rolling, workoutDate, zone, fallbackMaxHr, recentRhr, authoritativeStop,
            )
            WorkoutDetailSnapshot(rolling, loaded, pk.await())
        }
        previousRolling = result.rolling
        if (cacheKey.canCacheBiohackLoad(startGeneration)) {
            cache.put(cacheKey, result, result.approxBytes(), identity.inputs)
        }
        snapshot = result
    }
    val value = snapshot ?: WorkoutDetailSnapshot()
    return WorkoutDetailDisplay(value.loaded, value.pkLoad, recentRhr)
}

private fun WorkoutDetailSnapshot.approxBytes(): Long = 24_576L +
    96L * (loaded.hrSamples.size + loaded.routeTrack.size + pkLoad.doseTickEpochs.size) +
    512L * rolling.bounceDailyByDay.size + estimateGooseTrainingBytes(rolling.trainingSnapshot, rolling.strengthReport)

@Composable
fun GooseWorkoutDetailScreen(
    workout: WorkoutRow,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit = { _, _ -> },
    onOpenBodyLoadPk: (epochDay: Long) -> Unit = {},
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val trackedStop by viewModel.trackedRecoveryStop.collectAsStateWithLifecycle()
    var activeWorkout by remember(workout) { mutableStateOf(workout) }
    val authoritativeStop = GooseLogic.matchesTrackedStop(activeWorkout, trackedStop)
    var localRpeMutationRevision by remember { mutableLongStateOf(-1L) }
    var inFlightLocalRpeMutations by remember { mutableIntStateOf(0) }
    var highlightedZone by remember(activeWorkout.deviceId, activeWorkout.startTs, activeWorkout.endTs) { mutableStateOf<Int?>(null) }
    var scrubTimestampSec by remember(activeWorkout.deviceId, activeWorkout.startTs, activeWorkout.endTs) { mutableStateOf<Long?>(null) }
    var showEditSheet by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showProgressionView by rememberSaveable(activeWorkout.deviceId, activeWorkout.startTs, activeWorkout.endTs) { mutableStateOf(false) }
    var progressionExerciseId by rememberSaveable(activeWorkout.deviceId, activeWorkout.startTs, activeWorkout.endTs) { mutableStateOf<String?>(null) }

    val zone = ZoneId.systemDefault()
    val workoutDate = Instant.ofEpochSecond(activeWorkout.startTs).atZone(zone).toLocalDate()
    val fallbackMaxHr = runCatching { ProfileStore.from(context.applicationContext).hrMax }.getOrDefault(190)
    val distanceUnitSystem = remember(context) { UnitPrefs.distanceSystem(context) }
    val detail = rememberWorkoutDetailSnapshot(
        viewModel, activeWorkout, workoutDate, zone, authoritativeStop, fallbackMaxHr,
        localRpeMutationRevision, inFlightLocalRpeMutations,
    )
    val loaded = detail.loaded
    val pkLoad = detail.pkLoad
    val fallbackRestingHr = detail.fallbackRestingHr
    var currentRpe by remember(activeWorkout) {
        mutableStateOf(loaded.sessionDetail?.rating?.rpe?.roundToInt())
    }
    LaunchedEffect(loaded.sessionDetail) {
        loaded.sessionDetail?.let { currentRpe = it.rating?.rpe?.roundToInt() }
    }

    val derived = rememberWorkoutDetailDerived(
        workout = activeWorkout,
        loaded = loaded,
        authoritativeStop = authoritativeStop,
        fallbackMaxHr = fallbackMaxHr,
        fallbackRestingHr = fallbackRestingHr,
        zone = zone,
        coreRevision = coreRevision,
    )
    val canEditOrDelete = WorkoutEditing.classify(activeWorkout.source).let {
        it == com.noop.ui.WorkoutSource.MANUAL || it == com.noop.ui.WorkoutSource.DETECTED
    }

    AnimatedContent(
        targetState = showProgressionView,
        transitionSpec = { GooseMotion.drillTransition(targetState) },
        label = "workout_strength_progression",
    ) { isProgressionOpen ->
        if (isProgressionOpen) {
            GooseStrengthProgressionView(
                initialExerciseId = progressionExerciseId,
                dismissedWorkouts = loaded.dismissedWorkouts,
                onBack = { showProgressionView = false },
                initialStrengthReport = loaded.strengthReport,
                initialSnapshot = loaded.trainingSnapshot,
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(tokens.surfaceInstrument)
                    .navigationBarsPadding(),
            ) {
                GooseSubpageHeader(
                    title = WorkoutEditing.displaySport(activeWorkout.sport),
                    subtitle = "$workoutDate · ${GooseLogic.formatEpochTime(activeWorkout.startTs)} – ${GooseLogic.formatEpochTime(activeWorkout.endTs)}",
                    onBack = onBack,
                    instrumentMode = true,
                )

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    WorkoutDetailScrollBody(
                        workout = activeWorkout,
                        workoutDate = workoutDate,
                        zone = zone,
                        loaded = loaded,
                        derived = derived,
                        pkLoad = pkLoad,
                        distanceUnitSystem = distanceUnitSystem,
                        highlightedZone = highlightedZone,
                        scrubTimestampSec = scrubTimestampSec,
                        currentRpe = currentRpe,
                        canEditOrDelete = canEditOrDelete,
                        onScrubTimestampChanged = { scrubTimestampSec = it },
                        onToggleZone = { z -> highlightedZone = if (highlightedZone == z) null else z },
                        onSelectRpe = { next ->
                            currentRpe = next
                            val rateId = loaded.resolvedSessionId.ifBlank {
                                GooseTrainingSessionResolver.candidateSessionIds(activeWorkout).first()
                            }
                            val dismissedList = loaded.dismissedWorkouts
                            val dayIso = workoutDate.toString()
                            scope.launch {
                                submitWorkoutRpeMutation(
                                    sessionId = rateId,
                                    rpe = next,
                                    dayIso = dayIso,
                                    dismissedWorkouts = dismissedList,
                                    onMutationStartOnCaller = { inFlightLocalRpeMutations++ },
                                    onMutationSettledOnCaller = { latestRevision ->
                                        if (latestRevision != null) {
                                            localRpeMutationRevision = latestRevision
                                        }
                                        inFlightLocalRpeMutations = (inFlightLocalRpeMutations - 1).coerceAtLeast(0)
                                    },
                                )
                            }
                        },
                        onOpenExerciseProgression = { exId ->
                            progressionExerciseId = exId
                            showProgressionView = true
                        },
                        onOpenDoseDetail = onOpenDoseDetail,
                        onOpenBodyLoadPk = onOpenBodyLoadPk,
                        onEdit = { showEditSheet = true },
                        onDelete = { showDeleteConfirm = true },
                    )
                    GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
                }
            }
        }
    }

    if (showEditSheet) {
        GooseManualWorkoutSheet(
            selectedDate = workoutDate,
            editing = activeWorkout,
            viewModel = viewModel,
            initialRpe = currentRpe,
            existingSessionId = loaded.resolvedSessionId,
            onSaved = { updatedRow, updatedRpe ->
                activeWorkout = updatedRow
                currentRpe = updatedRpe
            },
            onDismiss = { showEditSheet = false },
        )
    }

    if (showDeleteConfirm) {
        WorkoutDeleteConfirmDialog(
            workoutDate = workoutDate,
            onDismiss = { showDeleteConfirm = false },
            onConfirm = {
                showDeleteConfirm = false
                viewModel.deleteWorkout(activeWorkout)
                onBack()
            },
        )
    }
}

@Composable
private fun WorkoutDetailScrollBody(
    workout: WorkoutRow,
    workoutDate: LocalDate,
    zone: ZoneId,
    loaded: WorkoutDetailLoaded,
    derived: WorkoutDetailDerived,
    pkLoad: WorkoutPkLoadResult,
    distanceUnitSystem: com.noop.prefs.UnitSystem,
    highlightedZone: Int?,
    scrubTimestampSec: Long?,
    currentRpe: Int?,
    canEditOrDelete: Boolean,
    onScrubTimestampChanged: (Long?) -> Unit,
    onToggleZone: (Int) -> Unit,
    onSelectRpe: (Int?) -> Unit,
    onOpenExerciseProgression: (String?) -> Unit,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: (epochDay: Long) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val durationS = (workout.durationS ?: (workout.endTs - workout.startTs).toDouble()).coerceAtLeast(1.0)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        WorkoutDetailSummaryPanel(
            workout = workout,
            durationMin = durationS / 60.0,
            workoutEffort = loaded.workoutEffort,
            zone = zone,
        )

        Spacer(Modifier.height(10.dp))

        // Zone-Banded Scrubbable HR Curve with HRR-60s marker & trim shading (`2.5`, `C13`)
        GooseInstrumentPanel(
            title = "HEART RATE TRACE",
            trailing = if (loaded.hrSamples.isNotEmpty()) "${loaded.hrSamples.size} PTS · ${loaded.hrGrainTag}" else "NO HR TRACE",
        ) {
            if (loaded.hrSamples.isEmpty()) {
                Text(
                    text = "NO HR TRACE",
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    modifier = Modifier.padding(vertical = 18.dp),
                )
            } else {
                GooseWorkoutHrChart(
                    datasetKey = derived.datasetKey,
                    samples = loaded.hrSamples,
                    workoutStartTs = workout.startTs,
                    workoutEndTs = workout.endTs,
                    zoneModel = derived.zoneBreakdown.zoneModel,
                    grainTag = loaded.hrGrainTag,
                    peakHeldBpm = loaded.workoutEffort?.peakHeld,
                    trim = loaded.workoutEffort?.trim,
                    hrrGeometry = derived.hrrGeometry,
                    highlightedZone = highlightedZone,
                    zone = zone,
                    doseTickEpochs = pkLoad.doseTickEpochs,
                    onScrubTimestampChanged = onScrubTimestampChanged,
                )
            }
        }

        // Modality-aware telemetry panels (Strength ledger, GPS vector track, On-water Sailing)
        loaded.sessionDetail?.takeIf { it.groups.isNotEmpty() }?.let { strengthDetail ->
            Spacer(Modifier.height(10.dp))
            GooseStrengthLedgerPanel(
                detail = strengthDetail,
                strengthReport = loaded.strengthReport,
                snapshot = loaded.trainingSnapshot,
                zone = zone,
                onOpenExerciseProgression = onOpenExerciseProgression,
            )
        }
        if (loaded.routeTrack.size >= 2) {
            Spacer(Modifier.height(10.dp))
            GooseWorkoutRouteTrackPanel(
                trackPoints = loaded.routeTrack,
                workoutStartTs = workout.startTs,
                durationS = durationS,
                recordedDistanceM = workout.distanceM,
                scrubTimestampSec = scrubTimestampSec,
                unitSystem = distanceUnitSystem,
            )
        }
        loaded.sailingReport?.let { sailing ->
            Spacer(Modifier.height(10.dp))
            GooseWorkoutSailingPanel(report = sailing)
        }
        loaded.sportBounceBack?.let { bounceProf ->
            Spacer(Modifier.height(10.dp))
            GooseSportBounceBackPanel(
                profile = bounceProf,
                sessionComparison = loaded.sessionBounceComparison,
            )
        }

        pkLoad.snapshot?.let { pkSnap ->
            Spacer(Modifier.height(10.dp))
            GooseWorkoutPkContextPanel(
                snapshot = pkSnap,
                epochDay = workoutDate.toEpochDay(),
                zone = zone,
                onOpenDoseDetail = onOpenDoseDetail,
                onOpenBodyLoadPk = { onOpenBodyLoadPk(workoutDate.toEpochDay()) },
            )
        }

        Spacer(Modifier.height(10.dp))

        WorkoutDetailZonesAndRpeSection(
            workout = workout,
            zoneModel = derived.zoneBreakdown.zoneModel,
            maxHr = derived.maxHr,
            zones = derived.zoneBreakdown.slices,
            refusalTag = derived.zoneBreakdown.refusalTag,
            highlightedZone = highlightedZone,
            onToggleZone = onToggleZone,
            currentRpe = currentRpe,
            onSelectRpe = onSelectRpe,
        )

        if (canEditOrDelete) {
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GooseGhostButton(
                    text = "Edit",
                    icon = Icons.Rounded.Edit,
                    onClick = onEdit,
                    modifier = Modifier.weight(1f),
                )
                GooseGhostButton(
                    text = "Delete",
                    icon = Icons.Rounded.Delete,
                    accent = tokens.signalRecoveryLow,
                    onClick = onDelete,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun WorkoutDeleteConfirmDialog(
    workoutDate: LocalDate,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = tokens.surfaceSlab,
        titleContentColor = tokens.contentPrimary,
        textContentColor = tokens.contentSecondary,
        title = { Text("Delete activity?", style = GooseType.CardTitle) },
        text = {
            Text(
                "Removes this session and rescores Day Strain for $workoutDate.",
                style = GooseType.Body,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Delete", color = tokens.signalRecoveryLow, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = tokens.contentSecondary)
            }
        },
    )
}

@Composable
private fun WorkoutDetailSummaryPanel(
    workout: WorkoutRow,
    durationMin: Double,
    workoutEffort: CoreWorkoutEffort.WorkoutEffort?,
    zone: ZoneId,
) {
    val tokens = GooseTheme.tokens
    GooseInstrumentPanel(
        title = "SESSION SUMMARY",
        trailing = workout.strain?.let { "STR ${GooseLogic.formatStrainFromEffort(it)} / 21" } ?: "LOGGED",
        trailingColor = tokens.signalStrain,
    ) {
        GooseInstrumentKvRow(
            key = "DURATION",
            value = GooseLogic.formatDurationMinutes(durationMin),
        )
        GooseInstrumentKvRow(
            key = "AVG / MAX HR",
            value = "${workout.avgHr?.let { "$it" } ?: "—"} / ${workout.maxHr?.let { "$it" } ?: "—"} bpm",
        )
        val extraRows = buildList {
            GooseLogic.formatPeakHeld(workoutEffort?.peakHeld)?.let {
                add(Triple("PEAK HR · HELD", it, tokens.contentPrimary))
            }
            GooseLogic.formatHrr60(workoutEffort?.hrr60)?.let {
                add(Triple("HRR 60 S", it, tokens.contentPrimary))
            }
            GooseLogic.formatTrimWindow(workoutEffort?.trim, zone)?.let {
                add(Triple("ACTIVE", it, tokens.contentPrimary))
            }
            GooseLogic.formatCoveragePercent(
                workoutEffort?.effort?.coverage,
                workoutEffort?.effort?.lowCoverage == true,
            )?.let {
                add(Triple("HR COVERAGE", it, tokens.signalWarning))
            }
        }
        val hasDistance = (workout.distanceM ?: 0.0) > 0.0
        GooseInstrumentKvRow(
            key = "ENERGY",
            value = workout.energyKcal?.let { "${it.roundToInt()} kcal" } ?: "—",
            showRule = hasDistance || extraRows.isNotEmpty(),
        )
        if (hasDistance) {
            GooseInstrumentKvRow(
                key = "DISTANCE",
                value = String.format(Locale.US, "%.2f km", workout.distanceM!! / 1000.0),
                showRule = extraRows.isNotEmpty(),
            )
        }
        extraRows.forEachIndexed { idx, (k, v, color) ->
            GooseInstrumentKvRow(
                key = k,
                value = v,
                valueColor = color,
                showRule = idx < extraRows.lastIndex,
            )
        }
    }
}

@Composable
private fun WorkoutDetailZonesAndRpeSection(
    workout: WorkoutRow,
    zoneModel: GooseWorkoutHrMath.ZoneModel,
    maxHr: Int,
    zones: List<HrZoneSlice>,
    refusalTag: String?,
    highlightedZone: Int?,
    onToggleZone: (Int) -> Unit,
    currentRpe: Int?,
    onSelectRpe: (Int?) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val zoneHeaderMeta = if (zoneModel.isHrr) {
        "HRR ${zoneModel.restingHr!!.roundToInt()}–${zoneModel.maxHr.roundToInt()} BPM"
    } else {
        "MAX $maxHr BPM"
    }
    GooseInstrumentPanel(
        title = "HEART RATE ZONES",
        trailing = if (highlightedZone != null) "Z$highlightedZone ACTIVE · $zoneHeaderMeta" else zoneHeaderMeta,
    ) {
        if (zones.isEmpty() && refusalTag != null) {
            Text(
                text = "ZONES UNAVAILABLE · $refusalTag",
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else {
            zones.forEachIndexed { idx, slice ->
                val zColor = tokens.zoneColors.getOrElse(idx) { tokens.signalStrain }
                val isSelected = highlightedZone == slice.zone
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .goosePressable(pressedScale = 0.985f) { onToggleZone(slice.zone) }
                        .padding(vertical = 4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Z${slice.zone} · ${slice.name.uppercase()} (${slice.rangeLabel})",
                            style = GooseType.MonoCaption.copy(
                                color = if (isSelected) zColor else tokens.contentPrimary,
                            ),
                        )
                        Text(
                            text = GooseLogic.formatDurationMinutes(slice.minutes),
                            style = GooseType.MonoValue.copy(color = zColor),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    GooseMicroTickBar(
                        fraction = slice.fraction,
                        accent = zColor,
                        segments = 20,
                        height = 10.dp,
                    )
                }
                if (idx < zones.lastIndex) Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (isStrengthSportName(workout.sport) || currentRpe != null) {
        Spacer(Modifier.height(10.dp))
        GooseInstrumentPanel(
            title = "STRENGTH EFFORT RPE",
            trailing = currentRpe?.let { "RPE $it / 10" } ?: "UNRATED",
            trailingColor = tokens.signalStrain,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                (1..10).forEach { rpe ->
                    val active = currentRpe == rpe
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (active) tokens.signalStrain else tokens.surfaceElevated)
                            .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(6.dp))
                            .goosePressable(pressedScale = 0.94f) {
                                onSelectRpe(if (active) null else rpe)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = rpe.toString(),
                            style = GooseType.MonoCaption.copy(
                                color = if (active) tokens.contentOnPrimarySurface else tokens.contentPrimary,
                            ),
                        )
                    }
                }
            }
        }
    }
}
