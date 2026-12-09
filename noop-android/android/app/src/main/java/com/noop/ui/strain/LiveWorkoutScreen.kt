package com.noop.ui.strain

import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.prefs.ProfileStore
import com.noop.prefs.UnitSystem
import java.util.Locale
import com.noop.location.GpsSession
import com.noop.ui.goose.TimedDatum
import com.noop.ui.UnitFormatter
import com.noop.ui.ActiveWorkoutClock
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.GooseLogic
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay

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

/** Readings the live trace shows: about the last five minutes at one a second. */
private const val LIVE_TRACE_SAMPLES = 300

/** Seconds of active time, ticking once a second while the session runs and the page is started. */
@Composable
private fun liveElapsedSeconds(startMs: Long, pausedAtMs: Long?, pausedDurationMs: Long): Long {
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
    return ActiveWorkoutClock.activeElapsedSeconds(startMs = startMs, pausedAtMs = pausedAtMs, pausedDurationMs = pausedDurationMs, nowMs = nowMs)
}

/** "24:10" under an hour, "1:02:03" from an hour on. */
internal fun formatLiveElapsed(elapsedS: Long): String {
    val s = elapsedS.coerceAtLeast(0L)
    val hh = s / 3600
    val mm = (s % 3600) / 60
    val ss = s % 60
    return if (hh > 0) String.format(Locale.US, "%d:%02d:%02d", hh, mm, ss) else String.format(Locale.US, "%02d:%02d", mm, ss)
}

/** The live major's words (DESIGN-SPEC-R5 §6.3): what is running, for how long, how far, and the heart now. */
internal data class LiveMajorText(val kicker: String, val value: String, val comparison: String?, val context: String)

/**
 * `Live · Running`, the elapsed time as the Monument, the GPS distance beside it, and `152 bpm · Z3 · 4:49 /km avg`.
 * [distanceM] and [paceSecPerKm] are null until GPS has measured them. Before the first heart-rate reading (06g)
 * the context is `HR — · 4:49 /km avg`: no heart-rate-derived figure, while the GPS ones stay live.
 */
internal fun liveMajorText(
    sport: String,
    elapsedS: Long,
    distanceM: Double?,
    bpm: Int?,
    zone: Int?,
    paceSecPerKm: Double?,
    system: UnitSystem,
): LiveMajorText {
    val pace = paceSecPerKm?.takeIf { it.isFinite() && it > 0.0 }?.let { "${UnitFormatter.paceFromSecPerKm(it, system)} avg" }
    val heart = if (bpm == null) listOf("HR —") else listOf("$bpm bpm", zone?.let { "Z$it" } ?: "below Z1")
    return LiveMajorText(
        kicker = "Live · $sport",
        value = formatLiveElapsed(elapsedS),
        comparison = distanceM?.let { UnitFormatter.distanceFromMeters(it, system) },
        context = (heart + listOfNotNull(pace)).joinToString(" · "),
    )
}

/** The running session: heart rate now and its zone over the live trace, then the session's load and controls. */
@Composable
fun LiveWorkoutScreen(
    viewModel: AppViewModel,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val active by viewModel.activeWorkout.collectAsStateWithLifecycle()
    val endNotice by viewModel.endNotice.collectAsStateWithLifecycle()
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

    val resolvedHrMax by ProfileStore.resolvedHrMax.collectAsStateWithLifecycle() // the core's HRmax, refreshed off main
    val maxHr = remember(resolvedHrMax) { ProfileStore.from(context.applicationContext).hrMax }
    val distanceUnitSystem = rememberDistanceUnitSystem()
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

    val current = active
    val gps by GpsSession.state.collectAsStateWithLifecycle()
    // Off the main thread: every fix and every sample re-reads the whole session, which grows to hours of data.
    // Conflated, so a slow pass skips to the newest inputs instead of queueing.
    val liveSplits by produceState<LiveSplitState?>(null, viewModel, liveZoneModel, distanceUnitSystem, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            combine(GpsSession.state, viewModel.activeWorkout) { g, w -> g.points to w }
                .conflate()
                .map { (points, w) ->
                    w?.let {
                        liveSplitState(
                            points = if (it.gpsEnabled) points else emptyList(),
                            samples = it.samples.map { s -> TimedDatum(s.ts, s.bpm.toDouble()) },
                            windowStartS = it.startMs / 1000L,
                            nowS = System.currentTimeMillis() / 1000L,
                            zoneModel = liveZoneModel,
                            system = distanceUnitSystem,
                        )
                    }
                }
                .flowOn(Dispatchers.Default)
                .collect { value = it }
        }
    }
    var showOptions by remember { mutableStateOf(false) }
    val liveBpm = current?.let { bpm ?: live.heartRate ?: it.samples.lastOrNull()?.bpm }
    val liveZone = liveBpm?.let { GooseWorkoutHrMath.zoneForBpm(it.toDouble(), liveZoneModel) }
    val liveZoneBands = remember(liveZoneModel) { hrZoneBands(liveZoneModel) }
    val zoneColor = liveZone?.let { tokens.zoneColors.getOrElse(it - 1) { tokens.signalStrain } } ?: tokens.contentSecondary
    GoosePageShell(
        title = current?.sport?.name ?: "Live session",
        subtitle = when {
            current?.autoPaused == true -> "Auto-paused"
            current?.pausedAtMs != null -> "Paused"
            else -> "Recording"
        },
        onBack = onClose,
        trailing = { GooseTextDoor("⋯", onClick = { showOptions = true }) },
        major = {
            if (current == null) {
                GooseEmptyState(title = "No active workout", reason = endNotice ?: "Session ended or not started", actionLabel = "Close", onAction = onClose)
            } else {
                // Honest floor: no two fixes yet means no distance and no pace, never a 0 m read as measured.
                val fixes = current.gpsEnabled && gps.points.size >= 2
                val text = liveMajorText(
                    sport = current.sport.name,
                    elapsedS = liveElapsedSeconds(current.startMs, current.pausedAtMs, current.pausedDurationMs),
                    distanceM = current.distanceM.takeIf { fixes },
                    bpm = liveBpm,
                    zone = liveZone,
                    paceSecPerKm = current.paceSecPerKm.takeIf { fixes },
                    system = distanceUnitSystem,
                )
                GooseMajorInstrument(
                    kicker = text.kicker,
                    statusRight = current.targetZone?.let { "Target Z$it" },
                    value = text.value,
                    useMonumentOdometer = true,
                    comparison = text.comparison,
                    contextLine = text.context,
                    // The live page has nothing to switch, so the plot takes the choice row's 48 dp (spine S4).
                    showChoiceRow = false,
                    // 06g: said once, here; GPS-only figures stay live below.
                    readout = if (liveBpm == null) ({
                        Text(liveWaitingCaption(current.gpsEnabled), style = GooseType.Caption.copy(color = tokens.contentSecondary))
                    }) else null,
                    plot = { plot ->
                        Column(plot, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                            // Five equal zone shares; the one the heart is in now is lit.
                            GooseProportionTrack(shares = (1..5).map { z ->
                                GooseProportionShare(0.2f, if (liveZone == z) tokens.zoneColors[z - 1] else tokens.trackSubtle)
                            })
                            val trace = current.samples.takeLast(LIVE_TRACE_SAMPLES).map { it.bpm.toFloat() }
                            GooseLiveWaveform(
                                samples = trace, color = zoneColor, capacity = LIVE_TRACE_SAMPLES,
                                range = liveHrRange(trace), zoneBands = liveZoneBands,
                            )
                        }
                    },
                )
            }
        },
    ) {
        if (current == null) return@GoosePageShell
        item(key = "live_load") {
            val strain = GooseLogic.effortToWhoopStrain(current.liveStrain) ?: 0.0
            // 06g: before the first reading nothing heart-rate-derived is shown, not even a zero.
            val hasHr = current.samples.isNotEmpty()
            // Honest floor: no two fixes yet means no distance and no pace, never a 0 m read as measured.
            val hasFixes = gps.points.size >= 2
            val hasPace = hasFixes && current.paceSecPerKm != null && current.paceSecPerKm.isFinite() && current.paceSecPerKm > 0.0
            GooseSection(
                title = "Session load",
                trailingDoor = "${GooseGlossary.STRAIN} so far " + if (hasHr) "${GooseLogic.formatStrain(strain)} / 21" else "—",
            ) {
                GooseProportionTrack(shares = listOf(GooseProportionShare(if (hasHr) (strain / 21.0).toFloat() else 0f, tokens.signalStrain)))
                GooseKeyValueRow(key = "Avg HR", value = if (hasHr && current.avgHr > 0) "${current.avgHr} bpm" else "—")
                GooseKeyValueRow(key = "Peak HR", value = if (hasHr && current.peakHr > 0) "${current.peakHr} bpm" else "—")
                GooseKeyValueRow(key = "Readings recorded", value = "${current.samples.size}", showRule = current.gpsEnabled)
                if (current.gpsEnabled) {
                    GooseKeyValueRow(
                        key = GooseGlossary.DISTANCE,
                        value = if (hasFixes) UnitFormatter.distanceFromMeters(current.distanceM, distanceUnitSystem) else "—",
                    )
                    GooseKeyValueRow(key = "Pace", value = if (hasPace) UnitFormatter.paceFromSecPerKm(current.paceSecPerKm, distanceUnitSystem) else "—", showRule = false)
                }
            }
        }
        val splitState = liveSplits
        if (splitState != null) item(key = "live_zones") { LiveTimeInZone(splitState) }
        item(key = "live_controls") {
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                    GooseGhostButton(
                        text = if (current.pausedAtMs != null) "Resume" else "Pause",
                        icon = if (current.pausedAtMs != null) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        onClick = { viewModel.toggleWorkoutPause() }, modifier = Modifier.weight(1f),
                    )
                    GoosePrimaryButton(text = "End and save", icon = Icons.Rounded.Stop, onClick = { if (viewModel.endWorkout()) onClose() }, modifier = Modifier.weight(1f))
                }
                GooseGhostButton(text = "Discard session", icon = Icons.Rounded.Delete, onClick = { confirmDiscard = true }, modifier = Modifier.fillMaxWidth())
            }
        }
    }

    if (showOptions) {
        LiveSessionOptions(onDismiss = { showOptions = false })
    }

    if (confirmDiscard) {
        GooseConfirmDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard live session?", style = GooseType.CardTitle) },
            text = { Text("Recorded samples from this workout will not be saved.", style = GooseType.Body) },
            confirmButton = {
                GooseTextDoor("Discard", onClick = {
                    confirmDiscard = false
                    viewModel.discardWorkout()
                    onClose()
                })
            },
            dismissButton = { GooseTextDoor("Keep recording", onClick = { confirmDiscard = false }) },
        )
    }
}

/** The one waiting caption (06g): heart rate is missing; with GPS on, distance and pace are not. */
internal fun liveWaitingCaption(gpsEnabled: Boolean): String =
    if (gpsEnabled) "Waiting for heart rate… distance and pace are live" else "Waiting for heart rate…"

/** The live header's `⋯`: session options, for now the workout voice cues (H8). */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun LiveSessionOptions(onDismiss: () -> Unit) {
    GooseModalSheet(
        onDismissRequest = onDismiss,
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true),
        title = "Session options",
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
            WorkoutVoiceCues()
        }
    }
}
