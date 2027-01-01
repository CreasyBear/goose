package com.noop.ui.device

import kotlin.math.hypot
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.analytics.ImuFeatureExtractor
import com.noop.ble.CaptureScreen
import com.noop.ble.LiveState.CaptureReconnect
import com.noop.ble.WhoopBleClient
import com.noop.corebridge.DiagnosticsAdapter
import com.noop.data.ExportPublicationDestination
import com.noop.data.mg.ImuArchive
import com.noop.data.mg.ImuEntry
import com.noop.export.EARLIER_EXPORT_LOST
import com.noop.export.EarlierDocumentLost
import com.noop.mgcore.ImuPayload
import com.noop.mgcore.ImuReading
import com.noop.mgcore.ImuSafety
import com.noop.mgcore.ImuStage
import com.noop.mgcore.Manoeuvre
import com.noop.protocol.RawImuSample
import com.noop.protocol.Whoop5RawImu
import com.noop.ui.DiagnosticsRead
import com.noop.ui.MotionPage
import com.noop.ui.MotionPageIntent
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseSettingsPage
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.biohack.LossQuestion
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseBadgeTag
import com.noop.ui.designsystem.GooseBentoPair
import com.noop.ui.designsystem.GooseConfirmModal
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCoreStatusRow
import com.noop.ui.designsystem.GooseCoreTabRow
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseModalDrawer
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GoosePlot
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.PlotSyncCursor
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.instruments.Core21GraphWell
import com.noop.ui.designsystem.instruments.GooseImuAcf
import com.noop.ui.designsystem.instruments.ImuAcfSpec
import com.noop.ui.designsystem.rememberGooseDateFormats
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.noop.ui.designsystem.GooseType

internal fun formatImuElapsed(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    return "%d:%02d:%02d".format(Locale.ROOT, safe / 3600L, (safe / 60L) % 60L, safe % 60L)
}

internal fun clampImuRateFraction(rateHz: Int, ceilingHz: Int = ImuReading.CEILING_HZ): Float {
    if (ceilingHz <= 0) return 0f
    return (rateHz.coerceIn(0, ceilingHz).toFloat() / ceilingHz.toFloat()).coerceIn(0f, 1f)
}

internal fun formatImuAutoStopLabel(minutes: Int): String =
    if (minutes < 60) "${minutes}m" else "${minutes / 60}h"

private class ImuScopeSample(
    val epochMs: Long,
    val elapsedSec: Float,
    val xG: Float,
    val yG: Float,
    val zG: Float,
    val dynamicG: Float,
)

private const val IMU_FOUND_AGAIN =
    "The list of motion recordings was rebuilt from saved files. None was lost."

internal const val MOTION_RECORDINGS_TITLE = "Motion recordings"
internal const val MOTION_RECORDINGS_EMPTY =
    "No motion recordings · Completed motion recordings appear here for export"

internal fun wearerImuStageLabel(stage: ImuStage): String = when (stage) {
    ImuStage.OPEN -> "Recording"
    ImuStage.SEALED -> "Saved"
    ImuStage.EXPORTED -> "Exported"
    ImuStage.PRUNED -> "Pruned"
    ImuStage.CORRUPT -> "Damaged"
}

private class LoadedImuScope(
    val samples: List<ImuScopeSample>,
    val totalSamples: Int,
    val durationSec: Int,
    val windowStartMs: Long,
    val windowEndMs: Long,
    val peakDynamicG: Float,
    val cadenceSpm: Int?,
    val gyroEnergyDps: Double,
    val sparklineBins: List<Double>,
    val acfLags: List<Float>,
    val acfCadenceHz: Double?,
    val interrupted: Boolean,
)

private fun computeImuAcf(values: List<Float>, sampleRateHz: Double = 100.0, maxLag: Int = 200): Pair<List<Float>, Double?> {
    if (values.size < maxLag + 100) return emptyList<Float>() to null
    val slice = if (values.size > 600) values.takeLast(600) else values
    val mean = slice.sumOf { it.toDouble() } / slice.size
    val centered = DoubleArray(slice.size) { slice[it].toDouble() - mean }
    var denom = 0.0
    for (v in centered) denom += v * v
    if (denom <= 1e-9) return emptyList<Float>() to null
    val lags = (0 until maxLag).map { lag ->
        var sum = 0.0
        for (i in 0 until centered.size - lag) sum += centered[i] * centered[i + lag]
        (sum / denom).coerceIn(-1.0, 1.0).toFloat()
    }
    val peak = (28 until lags.lastIndex).firstOrNull { idx ->
        lags[idx] > 0.2f && lags[idx] >= lags[idx - 1] && lags[idx] >= lags[idx + 1]
    }
    val cadenceHz = peak?.let { sampleRateHz / it.toDouble() }
    val bars = List(16) { lags[it * lags.lastIndex / 15] }
    return bars to cadenceHz
}

private fun formatImuClockMs(seconds: Float): String {
    val safe = seconds.coerceAtLeast(0f)
    val mins = (safe / 60f).toInt()
    val remSec = safe - mins * 60f
    return String.format(Locale.ROOT, "%02d:%05.2f", mins, remSec)
}

private fun formatSignedG(value: Float): String =
    String.format(Locale.ROOT, "%+.2f", value)

private suspend fun loadImuScope(
    filesDir: File,
    entry: ImuEntry,
): LoadedImuScope? = withContext(Dispatchers.IO) {
    val payloadFile = File(File(filesDir, "imu-capture"), "${entry.id}/session.imus")
    if (entry.digest == null || ImuPayload.sha256(payloadFile) != entry.digest) return@withContext null
    val records = ImuPayload.legacyRecords(payloadFile)
    if (records.size != entry.frames) return@withContext null
    if (records.isEmpty()) return@withContext null

    // Never compress a gap into a periodic signal or infer cadence across it.
    val tail = records.takeLast(8)
    val start = tail.indices.drop(1).lastOrNull { tail[it].ts - tail[it - 1].ts != 1L } ?: 0
    val windowRecords = tail.drop(start)
    val baseOffsetSec = records.size - windowRecords.size
    val totalCount = windowRecords.size * 100

    val rawSamples = ArrayList<RawImuSample>(totalCount)
    val scopeSamples = ArrayList<ImuScopeSample>(totalCount)
    var peakDyn = 0f
    val binCount = 16
    val binPeaks = FloatArray(binCount)

    windowRecords.forEachIndexed { secIdx, rec ->
        val cols = rec.columns
        for (i in 0 until 100) {
            val ax = (cols[i] * Whoop5RawImu.accelScale).toFloat()
            val ay = (cols[100 + i] * Whoop5RawImu.accelScale).toFloat()
            val az = (cols[200 + i] * Whoop5RawImu.accelScale).toFloat()
            val gx = cols[300 + i] * Whoop5RawImu.gyroScale
            val gy = cols[400 + i] * Whoop5RawImu.gyroScale
            val gz = cols[500 + i] * Whoop5RawImu.gyroScale
            rawSamples.add(RawImuSample(ax.toDouble(), ay.toDouble(), az.toDouble(), gx, gy, gz))

            val norm = hypot(hypot(ax, ay), az)
            val dyn = abs(norm - 1f)
            if (dyn > peakDyn) peakDyn = dyn

            val sampleIdx = secIdx * 100 + i
            val bin = ((sampleIdx * binCount) / totalCount.coerceAtLeast(1)).coerceIn(0, binCount - 1)
            if (dyn > binPeaks[bin]) binPeaks[bin] = dyn

            val elapsedSec = baseOffsetSec + secIdx + i / 100f
            scopeSamples.add(
                ImuScopeSample(
                    epochMs = (elapsedSec * 1000f).toLong(),
                    elapsedSec = elapsedSec,
                    xG = ax,
                    yG = ay,
                    zG = az,
                    dynamicG = dyn,
                ),
            )
        }
    }

    val features = ImuFeatureExtractor.extract(rawSamples, 100)
    val cadenceSpm = features.cadenceHz?.let { (it * 60.0).roundToInt() }
    val binMax = peakDyn.coerceAtLeast(0.5f)
    val sparkBins = binPeaks.map { (it / binMax).toDouble().coerceIn(0.0, 1.0) }
    val (acfLags, acfCadenceHz) = computeImuAcf(scopeSamples.map { it.dynamicG })
    val wStart = baseOffsetSec * 1000L
    val wEnd = (records.size * 1000L).coerceAtLeast(wStart + 1L)

    LoadedImuScope(
        samples = scopeSamples,
        totalSamples = records.size * 100,
        durationSec = records.size,
        windowStartMs = wStart,
        windowEndMs = wEnd,
        peakDynamicG = peakDyn,
        cadenceSpm = cadenceSpm,
        gyroEnergyDps = features.gyroEnergyDps,
        sparklineBins = sparkBins,
        acfLags = acfLags,
        acfCadenceHz = acfCadenceHz,
        interrupted = start > 0 || entry.partial || entry.dropped > 0,
    )
}

/** One status line while an IMU session records (or still has to stop), else the clasp ECG's; a tap opens the session. */
@Composable
internal fun GooseActiveCaptureStatus(ble: WhoopBleClient) {
    if (ecgInSample()) return
    val model by ble.imuSession.state.collectAsStateWithLifecycle()
    val session = rememberDiagnosticsSession(ble)
    var open by remember(session) { mutableStateOf(false) }
    if ((model.active || model.pending) && session.read().stop) {
        GooseState(
            model = StateSpec(
                kind = StateSpec.Kind.StatusBanner,
                message = if (model.pending) "Motion recording stop pending" else "Motion recording · ${formatImuElapsed(model.elapsed)}",
                action = Action("imu_open", "Open"),
                status = if (model.pending) StateSpec.Status.Warning else StateSpec.Status.Syncing,
            ),
        ) { open = true }
    } else {
        GooseEcgLiveStatus(ble)
    }
    if (open) MotionRoute(ble) { open = false }
}

/**
 * IMU sessions on Core-14: 4-lane synchronized `GoosePlot` scope (`X`, `Y`, `Z`, `Dynamic`), Peak dynamic & Sampling
 * bentos, `Raw export / Session controls` drawer, and recorded sessions with verified ZIP export, prune and delete.
 */
@Composable
internal fun MotionRoute(ble: WhoopBleClient, dismiss: () -> Unit) {
    if (ecgInSample()) {
        LaunchedEffect(Unit) { dismiss() }
        return
    }
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.IMU_CAPTURE)
        GooseImuSessionContent(ble = ble, dismiss = dismiss)
    }
}

/** Pure full-screen IMU scope content for [MotionRoute], directly mountable in render tests. */
@Composable
internal fun GooseImuSessionContent(ble: WhoopBleClient, dismiss: () -> Unit) {
    if (ecgInSample()) {
        MotionPage(DiagnosticsRead(sample = true)) {}
        return
    }
    val session = rememberDiagnosticsSession(ble)
    key(session) { MotionHost(ble, session, dismiss) }
}

@Composable
private fun MotionHost(ble: WhoopBleClient, session: DiagnosticsSession, dismiss: () -> Unit) {
        val controller = ble.imuSession
        val observed by controller.state.collectAsStateWithLifecycle()
        val state = if ((observed.active || observed.pending) && !controller.producerBelongsTo(session.device))
            com.noop.ble.ImuDisplay(note = "Return to the recording strap to stop") else observed
        val changes by controller.changes.collectAsStateWithLifecycle()
        val live by ble.state.collectAsStateWithLifecycle()
        val reserved by ble.capturePriority.reserved.collectAsStateWithLifecycle()
        val backgroundRetry by ble.backgroundHistoryReconnect.collectAsStateWithLifecycle(initialValue = false)
        val reconnectAction = live.captureReconnectAction(reserved, backgroundRetry)
        val ecg by ble.ecgCaptureLifecycleState.collectAsStateWithLifecycle()
        val variant by ble.whoop5VariantFlow.collectAsStateWithLifecycle()
        val context = LocalContext.current
        val prefs = ble.assembly.puffinExperiment
        val consent = rememberStoredFlag { prefs.imuEnabled }
        var minutes by rememberSaveable { mutableIntStateOf(30) }
        var entries by remember { mutableStateOf(emptyList<ImuEntry>()) }
        var revision by remember { mutableIntStateOf(0) }
        var delete by remember { mutableStateOf<ImuEntry?>(null) }
        var message by remember { mutableStateOf<String?>(null) }
        var selectedEntryId by remember { mutableStateOf<String?>(null) }
        var loadedScope by remember { mutableStateOf<Pair<ImuEntry, LoadedImuScope>?>(null) }
        var archiveStatus by remember { mutableStateOf<String?>("Reading recordings…") }
        val syncCursor = remember { PlotSyncCursor() }
        var drawerVisible by rememberSaveable { mutableStateOf(false) }
        val listState = rememberLazyListState()
        val scope = rememberCoroutineScope()
        val colors = GooseTheme.colors
        val dates = rememberGooseDateFormats()

        LaunchedEffect(changes, revision, live.connected, session) {
            if (!session.current()) {
                entries = emptyList()
                archiveStatus = "Archive unavailable"
                return@LaunchedEffect
            }
            try {
                val next = controller.entries()
                if (!session.current()) return@LaunchedEffect
                entries = next.filter { it.device == session.device || it.isFoundAgain }
                archiveStatus = null
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                entries = emptyList()
                archiveStatus = "Archive unavailable"
            }
        }

        val archived = remember(entries) { entries.filter { it.stage != ImuStage.OPEN } }
        val inspectableEntry = remember(archived, selectedEntryId) {
            archived.firstOrNull { it.id == selectedEntryId && (it.stage == ImuStage.SEALED || it.stage == ImuStage.EXPORTED) }
                ?: archived.firstOrNull { !it.isFoundAgain && (it.stage == ImuStage.SEALED || it.stage == ImuStage.EXPORTED) }
        }

        LaunchedEffect(inspectableEntry, revision) {
            val target = inspectableEntry
            if (target == null || !session.current()) {
                loadedScope = null
                syncCursor.cursorEpochMs = null
            } else {
                val loaded = try {
                    loadImuScope(context.filesDir, target)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    null
                }
                if (!session.current()) return@LaunchedEffect
                loadedScope = loaded?.let { target to it }
                if (loaded == null) message = "Could not read this recording."
                syncCursor.cursorEpochMs = loaded?.samples?.lastOrNull()?.epochMs
            }
        }

        val currentScope = loadedScope?.takeIf {
            session.current() && !observed.active && !observed.pending && it.first == inspectableEntry
        }?.second
        val selectedSample = remember(currentScope, syncCursor.cursorEpochMs) {
            val list = currentScope?.samples
            val cur = syncCursor.cursorEpochMs
            if (list.isNullOrEmpty() || cur == null) null else list.minByOrNull { abs(it.epochMs - cur) }
        }

        val truth by ble.strapOperationalTruth.collectAsStateWithLifecycle()
        val capability = session.read(mg = variant.isMG, ecgBusy = ecg.mayBeRunning)
        val hz = capability.rateHz
        val cad = state.reading.cadencePerMin.takeIf { capability.link }
        val focalValue = when {
            state.pending -> formatImuElapsed(state.elapsed)
            state.active -> cad?.let { "%.0f".format(Locale.ROOT, it) } ?: (hz?.toString() ?: "—")
            currentScope != null -> currentScope.cadenceSpm?.toString() ?: "—"
            else -> "—"
        }
        val focalUnit = when {
            state.pending -> ""
            state.active -> if (cad != null) "spm" else if (hz != null) "Hz" else ""
            currentScope != null -> if (currentScope.cadenceSpm != null) "spm" else ""
            else -> ""
        }
        val detailLabel = when {
            state.pending -> "Stop pending"
            state.active -> formatImuElapsed(state.elapsed)
            currentScope != null -> selectedSample?.let { formatImuClockMs(it.elapsedSec) } ?: formatImuElapsed(currentScope.durationSec.toLong())
            else -> "Standby"
        }

        val peakValue = when {
            state.active && capability.link && state.reading.enmoMg != null -> "%.0f mg".format(Locale.ROOT, state.reading.enmoMg)
            currentScope != null -> String.format(Locale.ROOT, "%.2f g", currentScope.peakDynamicG)
            else -> "—"
        }
        val rateValue = when {
            state.active -> hz?.let { "$it Hz" } ?: "—"
            currentScope != null -> "100 Hz"
            else -> "—"
        }
        val rateSamples = if (state.active && hz != null) state.reading.rates.map { clampImuRateFraction(it).toDouble() }
        else if (currentScope != null) List(12) { 1.0 }
        else emptyList()

        // Start on the same serial dispatcher as the lease. Leaving before dispatch cancels
        // the job. Once recording, the process controller and its status banner own Stop.
        val lifetime = remember(session) { MotionLifetime() }
        DisposableEffect(session) {
            onDispose {
                ble.cancelCaptureReplacement(CaptureScreen.IMU)
                lifetime.dispose(ble, session)
            }
        }
        val read = DiagnosticsRead(sample = false, motionAllowed = consent,
            motionRefusal = capability.refusal, canStop = capability.stop, rateHz = hz,
            note = state.note ?: if (state.pending) "Stop pending" else null)
        fun send(intent: MotionPageIntent) {
            if (!session.current()) return
            when (intent) {
                MotionPageIntent.Options -> drawerVisible = true
                is MotionPageIntent.Allow -> {
                    prefs.imuEnabled = intent.enabled
                    if (!intent.enabled && session.read().stop) controller.stop("Opted out")
                }
                MotionPageIntent.Start -> {
                    val link = ble.assembly.history.connectGeneration
                    val duration = minutes
                    scope.launch(ble.assembly.bleDispatcher) {
                        if (link == ble.assembly.history.connectGeneration && session.read().start) {
                            lifetime.start(ble, duration)
                        }
                    }
                }
                MotionPageIntent.Stop -> if (session.read().stop) controller.stop()
            }
        }
        GooseSettingsPage(
            header = GooseHeader(title = "Motion recording", back = GooseAction("Back", run = dismiss)),
            listState = listState,
            modifier = Modifier.testTag("imu_session_scaffold"),
            sections = emptyList(),
            card = {
                MotionPage(read, ::send)
                if (currentScope?.interrupted == true) {
                    CoreText("Gap in recording. Showing the last continuous stretch.", role = GooseType.Detail)
                }
                Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
                    GooseSurface(
                        tier = Tier.Instrument,
                        wash = when {
                            state.pending -> Wash.Hero(Signal.Warning)
                            state.active -> Wash.Hero(Signal.Recovery)
                            else -> Wash.None
                        },
                        cornerMark = false,
                        modifier = Modifier.testTag("imu_scope"),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                CoreText(
                                    when {
                                        state.pending -> "Stop pending"
                                        state.active -> "Live capture · 100 Hz"
                                        currentScope != null -> "Accelerometer · ${currentScope.durationSec} s"
                                        else -> "Standby · 100 Hz target"
                                    },
                                    role = GooseType.AxisTabular,
                                    color = if (state.pending) colors.signalWarning else if (state.active) colors.signalRecoveryHigh else colors.contentSecondary,
                                )
                                GooseBadgeTag(
                                    text = when {
                                        state.active -> "Recording"
                                        currentScope != null -> "gyro ${String.format(Locale.ROOT, "%.0f", currentScope.gyroEnergyDps)} °/s"
                                        else -> truth.badge
                                    },
                                    textColor = if (state.active) colors.signalRecoveryHigh else colors.coreMeta,
                                    mono = true,
                                )
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
                                GooseNumeral(
                                    value = focalValue,
                                    unit = focalUnit.ifBlank { null },
                                    type = Core14Type.Focal(48),
                                    spoken = "$focalValue $focalUnit, $detailLabel",
                                )
                                CoreText(detailLabel, size = 13, tabular = true, color = colors.contentSecondary)
                            }
                            if (currentScope == null) {
                                CoreText("Movement · Not measured", role = GooseType.Detail)
                                CoreText("Turning · Not measured", role = GooseType.Detail)
                            } else {
                                val domain = currentScope.windowStartMs..currentScope.windowEndMs
                                val scopeSamples = currentScope.samples
                                Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
                                    Column(
                                        Modifier.fillMaxWidth().padding(GooseSpacing.S8),
                                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                                    ) {
                                        listOf(
                                            Triple("X · g", Signal.Sleep, scopeSamples.map { PlotSpec.Sample(it.epochMs, it.xG.toDouble()) } to (-2.5..2.5)),
                                            Triple("Y · g", Signal.Recovery, scopeSamples.map { PlotSpec.Sample(it.epochMs, it.yG.toDouble()) } to (-2.5..2.5)),
                                            Triple("Z · g", Signal.Strain, scopeSamples.map { PlotSpec.Sample(it.epochMs, it.zG.toDouble()) } to (-1.5..3.5)),
                                            Triple("Dynamic · g", Signal.Neutral, scopeSamples.map { PlotSpec.Sample(it.epochMs, it.dynamicG.toDouble()) } to (0.0..3.0)),
                                        ).forEachIndexed { idx, (label, sig, ptsAndRange) ->
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                                CoreText(label, size = 11, color = colors.contentSecondary)
                                                val cursorRead = when (idx) {
                                                    0 -> selectedSample?.let { formatSignedG(it.xG) }
                                                    1 -> selectedSample?.let { formatSignedG(it.yG) }
                                                    2 -> selectedSample?.let { formatSignedG(it.zG) }
                                                    else -> selectedSample?.let { String.format(Locale.ROOT, "%.2f", it.dynamicG) }
                                                } ?: "—"
                                                CoreText(cursorRead, size = 11, tabular = true, color = colors.contentPrimary)
                                            }
                                            GoosePlot(
                                                model = PlotSpec(
                                                    id = "imu_lane_$idx",
                                                    mode = PlotSpec.Mode.Line,
                                                    domain = domain,
                                                    values = ptsAndRange.second,
                                                    lanes = listOf(PlotSpec.Lane("imu_$idx", sig, ptsAndRange.first)),
                                                    axisFormat = PlotSpec.AxisFormat.MinutesSeconds,
                                                    axisLabels = idx == 3,
                                                    height = 64.dp,
                                                    spoken = "$label scope",
                                                ),
                                                syncCursor = syncCursor,
                                                twin = {},
                                            ) {}
                                        }
                                    }
                                }
                                if (currentScope.acfLags.isNotEmpty()) {
                                    val acfLabel = currentScope.acfCadenceHz?.let {
                                        String.format(Locale.ROOT, "Cadence · %.2f Hz", it)
                                    } ?: "Cadence · No peak"
                                    GooseImuAcf(
                                        spec = ImuAcfSpec(
                                            id = "imu_acf_scope",
                                            spoken = "Motion cadence, $acfLabel",
                                            lags = currentScope.acfLags,
                                            cadenceLabel = acfLabel,
                                            height = 72.dp,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
                GooseBentoPair(
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                    first = {
                        GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.testTag("imu_tile_peak")) {
                            Column(Modifier.fillMaxWidth().padding(bottom = GooseSpacing.S8)) {
                                GooseCoreNavRow(
                                    title = if (state.active) "Movement" else "Peak dynamic",
                                    valueText = peakValue,
                                    onClick = { drawerVisible = true },
                                )
                                val bins = currentScope?.sparklineBins ?: rateSamples
                                if (bins.size >= 2) {
                                    Box(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                                        GooseMeter(
                                            MeterSpec(
                                                mode = MeterSpec.Mode.Spark,
                                                samples = bins,
                                                domain = 0.0..1.0,
                                                signal = Signal.Sleep,
                                                spoken = "Dynamic acceleration $peakValue",
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    },
                    second = {
                        GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.testTag("imu_tile_sampling")) {
                            Column(Modifier.fillMaxWidth().padding(bottom = GooseSpacing.S8)) {
                                GooseCoreNavRow(
                                    title = "Sampling",
                                    valueText = rateValue,
                                    onClick = { drawerVisible = true },
                                )
                                Box(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                                    GooseMeter(
                                        MeterSpec(
                                            mode = MeterSpec.Mode.Led,
                                            samples = listOf(if (state.active && hz != null) clampImuRateFraction(hz, 100).toDouble() else if (currentScope != null) 1.0 else 0.0),
                                            domain = 0.0..1.0,
                                            signal = Signal.Sleep,
                                            spoken = "Sampling rate $rateValue",
                                            pips = 24,
                                        ),
                                    )
                                }
                            }
                        }
                    },
                )
            },
            last = {
                GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4), Arrangement.SpaceBetween, Alignment.CenterVertically) { CoreText(MOTION_RECORDINGS_TITLE, role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.weight(1f)); ("${archived.size}")?.takeIf { it.isNotBlank() }?.let { t -> CoreText(t, role = GooseType.Caption, color = GooseTheme.colors.coreMeta) } }
                    if (archived.isEmpty()) {
                        GooseState(
                            StateSpec(
                                kind = StateSpec.Kind.Empty,
                                message = archiveStatus ?: MOTION_RECORDINGS_EMPTY,
                            ),
                        ) {}
                    }
                    archived.forEach { e ->
                        key(e.id) {
                            val stage = listOfNotNull(
                                wearerImuStageLabel(e.stage),
                                "Partial".takeIf { e.partial },
                            )
                            val isSelected = inspectableEntry?.id == e.id
                            GooseCoreNavRow(
                                title = dates.dayTime(Instant.ofEpochMilli(e.started), ZoneId.systemDefault()),
                                subtitle = listOfNotNull(
                                    if (e.digest == null) "Recording unavailable" else "${e.frames} s · ${e.dropped} dropped",
                                    e.fault?.let { "Recovery: $it" },
                                    "Strap not known".takeIf { e.isFoundAgain },
                                    if (isSelected) "Shown above" else null,
                                ).joinToString(" · "),
                                valueText = stage.joinToString(" · "),
                                chevron = e.stage == ImuStage.SEALED || e.stage == ImuStage.EXPORTED,
                                onClick = if (e.stage == ImuStage.SEALED || e.stage == ImuStage.EXPORTED) {
                                    { selectedEntryId = e.id }
                                } else null,
                            )
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                            ) {
                                if (e.stage == ImuStage.SEALED || e.stage == ImuStage.EXPORTED) {
                                    GooseImuExportActions(e, controller.archive, session) { revision++ }
                                }
                                if (e.stage == ImuStage.EXPORTED) {
                                    GooseCoreActionPill(
                                        label = "Prune",
                                        onClick = {
                                            scope.launch {
                                                try {
                                                    if (!session.current()) return@launch
                                                    controller.archive.prune(e.id)
                                                    revision++
                                                } catch (ex: Exception) {
                                                    if (ex is CancellationException) throw ex
                                                    message = "Prune failed"
                                                }
                                            }
                                        },
                                    )
                                }
                                GooseCoreActionPill(label = "Delete", destructive = true, onClick = { delete = e })
                            }
                        }
                    }
                    listOfNotNull(IMU_FOUND_AGAIN.takeIf { archived.any { it.isFoundAgain } }, message).forEach {
                        CoreText(
                            it,
                            size = 12,
                            color = colors.contentSecondary,
                            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                        )
                    }
                }}
            },
        )

        if (drawerVisible) {
            GooseModalDrawer(
                title = "Raw export",
                subtitle = "Session controls",
                onDismiss = { drawerVisible = false },
            ) {
                GooseCoreStatusRow(
                    title = when {
                        state.pending -> "Stop pending"
                        state.active -> "Recording"
                        else -> "Standby"
                    },
                    detail = if (state.pending) "Waiting for the strap to confirm it stopped" else null,
                    dotColor = when {
                        state.pending -> colors.signalWarning
                        state.active -> colors.signalLabActive
                        else -> colors.contentTertiary
                    },
                )
                if (hz != null && state.reading.rates.size >= 2) {
                    GooseMeter(
                        MeterSpec(
                            mode = MeterSpec.Mode.Spark,
                            samples = state.reading.rates.takeLast(30).map { it.toDouble() },
                            domain = 0.0..ImuReading.CEILING_HZ.toDouble(),
                            signal = Signal.Recovery,
                            spoken = "Arrival rate over 30 seconds",
                            height = GooseSpacing.S32,
                        ),
                    )
                }
                CoreText("Arrival rate over 30 s · 0–${ImuReading.CEILING_HZ} Hz · target 100 Hz", size = 12, color = colors.contentSecondary)
                CoreText("Auto-stop after", size = 13, color = colors.contentSecondary)
                GooseCoreTabRow(
                    items = ImuSafety.minutes.map { it to formatImuAutoStopLabel(it) },
                    selected = minutes,
                    onSelect = { if (!state.active && !state.pending) minutes = it },
                )
                if (reconnectAction != CaptureReconnect.HIDDEN) {
                    GooseCoreStatusRow(
                        title = "History transfer holds the strap link",
                        detail = if (reconnectAction == CaptureReconnect.PENDING) "Reconnect pending, waiting for a clean link" else "Reconnect to put motion recording first",
                        dotColor = colors.signalWarning,
                    )
                    GooseCoreActionPill(
                        label = "Reconnect for capture",
                        enabled = capability.link && reconnectAction == CaptureReconnect.AVAILABLE,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (session.read().link && ble.state.value.captureReconnectAction(
                                    ble.capturePriority.reserved.value, backgroundRetry) == CaptureReconnect.AVAILABLE) {
                                ble.reconnectForCapture(CaptureScreen.IMU)
                            }
                        },
                    )
                }
                if (read.canStop) {
                    GooseCoreActionPill("Stop", modifier = Modifier.fillMaxWidth()) { send(MotionPageIntent.Stop) }
                } else {
                    GooseCoreActionPill(read.motionRefusal ?: "Record", solid = true, enabled = capability.start,
                        modifier = Modifier.fillMaxWidth()) { send(MotionPageIntent.Start) }
                }
                if (state.active && state.canMark && !state.pending) {
                    CoreText("Manoeuvre markers", size = 13, color = colors.contentSecondary)
                    Manoeuvre.entries.forEach { kind ->
                        GooseCoreActionPill(label = kind.name, modifier = Modifier.fillMaxWidth(), onClick = { if (session.read().stop && controller.state.value.canMark) controller.marker(kind) })
                    }
                }
                state.note?.let { CoreText(it, size = 12, color = colors.contentSecondary) }
            }
        }

        delete?.let { e ->
            GooseConfirmModal(
                title = "Delete motion recording?",
                message = "The local recording and its archive entry will be removed. ${LossQuestion.CANNOT_UNDO}",
                confirmLabel = LossQuestion.DELETE,
                dismissLabel = LossQuestion.KEEP,
                destructive = true,
                onConfirm = {
                    delete = null
                    scope.launch {
                        try {
                            if (!session.current()) return@launch
                            controller.archive.delete(e.id)
                            revision++
                        } catch (ex: Exception) {
                            if (ex is CancellationException) throw ex
                            message = "Delete failed"
                        }
                    }
                },
                onDismiss = { delete = null },
            )
        }
}

/** The message for a failed export, once [undo] was asked to put the document back as it was. No export receipt exists on this path. */
internal fun imuExportFailure(cause: Exception, undo: () -> Unit): String = try {
    undo()
    cause.message ?: "Export failed"
} catch (lost: EarlierDocumentLost) {
    EARLIER_EXPORT_LOST
}

/** Export one sealed session to a zip on device storage; the archive verifies the copy before it counts as exported. */
@Composable
internal fun GooseImuExportActions(entry: ImuEntry, archive: ImuArchive, session: DiagnosticsSession, refreshed: () -> Unit) {
    val colors = GooseTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember(entry.id) { mutableStateOf<String?>(null) }
    var requested by remember(entry.id) { mutableStateOf(false) }
    var exporting by remember(entry.id) { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(LocalCreateDocument("application/zip")) { uri ->
        val accepted = requested && session.current()
        requested = false
        if (uri != null && accepted) scope.launch {
            exporting = true
            try {
                withContext(Dispatchers.IO + NonCancellable) {
                    if (!session.current()) return@withContext
                    if (!isLocalAcquisitionDocument(context, uri)) throw IOException("Choose device storage")
                    SafExportPublicationDestination(context, uri).use { destination ->
                        try {
                            val guarded = object : ExportPublicationDestination by destination {
                                override fun openTarget() = if (session.current()) destination.openTarget() else null
                            }
                            archive.export(entry.id, guarded) {
                                if (session.current()) context.contentResolver.openInputStream(uri) else null
                            }
                        } catch (e: Exception) {
                            throw IOException(imuExportFailure(e, destination::undo), e)
                        }
                    }
                }
                if (!session.current()) return@launch
                message = "Export verified"
                refreshed()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                message = e.message ?: "Export failed"
            } finally {
                exporting = false
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        GooseCoreActionPill(
            label = "Export", enabled = !requested && !exporting && session.current(),
            onClick = {
                val name = String.format(Locale.ROOT, "%tY%<tm%<td_%<tH%<tM%<tS", Instant.ofEpochMilli(entry.started).atZone(ZoneId.systemDefault()))
                if (!session.current()) return@GooseCoreActionPill
                requested = true
                try {
                    picker.launch("goose_imu_$name.zip")
                } catch (_: android.content.ActivityNotFoundException) {
                    requested = false
                    message = "No file picker available"
                }
            },
        )
        message?.let {
            CoreText(
                text = it,
                size = 12,
                color = if (it == "Export verified") colors.signalLabActive else colors.contentSecondary,
            )
        }
    }
}

/** Only cancel a start submitted here, and only while that exact lease is still arming.
 * Closing an inspector must never stop an existing recording or a later restart. */
private class MotionLifetime {
    private var token: Long? = null
    private var closed = false

    fun start(ble: WhoopBleClient, minutes: Int) {
        if (closed) return
        val controller = ble.imuSession
        val previous = controller.ownerToken
        controller.start(minutes)
        if (previous == null) token = controller.ownerToken
    }

    fun dispose(ble: WhoopBleClient, session: DiagnosticsSession) {
        ble.assembly.handler.post {
            closed = true
            val controller = ble.imuSession
            val state = controller.state.value
            if (DiagnosticsAdapter.cancelOnDismiss(token, controller.ownerToken,
                    sameDevice = controller.producerBelongsTo(session.device), current = session.current(),
                    active = state.active, pending = state.pending, started = state.canMark)) {
                controller.stop("Capture interrupted")
            }
        }
    }
}
