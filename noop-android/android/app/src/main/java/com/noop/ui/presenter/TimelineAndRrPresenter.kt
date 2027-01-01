package com.noop.ui.presenter

import com.noop.domain.GooseSessionClocks
import com.noop.corebridge.TimelineAdapter
import com.noop.corebridge.RRHourQuery
import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.Route
import com.noop.analytics.spacetime.MicroSleepStage
import com.noop.analytics.spacetime.MicroRrBeat
import com.noop.analytics.spacetime.MicroSleepEpoch
import com.noop.analytics.spacetime.MicroNightTrace
import com.noop.analytics.spacetime.GooseSpacetimeMicroEngine
import com.noop.analytics.spacetime.RrTrace
import com.noop.analytics.spacetime.RrAutonomicFacts
import com.noop.analytics.spacetime.computeRrAutonomicFacts
import com.noop.data.GooseStoreGateway
import com.noop.prefs.NoopPrefs
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.formatFallbackTimeLabel

import com.noop.domain.DatasetKey

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCaffeineOnBoard
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEpochSeries
import com.noop.biohack.pk.UnitFamily
import com.noop.ui.designsystem.field.PkFieldBuilder
import com.noop.core.CoreReaderState
import com.noop.core.SampleVariant
import com.noop.core.runCatchingCancellable
import com.noop.ui.AppViewModel
import com.noop.ui.StrapStatusChrome
import com.noop.ui.designsystem.BedtimeGuillotineSlice
import com.noop.ui.designsystem.GooseBedtimeSliceEvaluator
import com.noop.domain.GooseChartRange
import com.noop.ui.designsystem.GoosePlaybackOutputStore
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.RrIntervalsModel
import com.noop.ui.designsystem.RrPaginatedRead
import com.noop.ui.designsystem.RrPlayback
import com.noop.ui.designsystem.RrPlaybackOutput
import com.noop.ui.designsystem.ScaleSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.SpacetimeScale
import com.noop.ui.designsystem.SpacetimeSeamEvent
import com.noop.ui.designsystem.SpacetimeSeamModel
import com.noop.ui.designsystem.SpacetimeTrendWindow
import com.noop.ui.designsystem.Timeline36hEvidence
import com.noop.ui.designsystem.buildRrIntervalsModel
import com.noop.ui.designsystem.clampSnappedCutoffEpochSec
import com.noop.ui.designsystem.defaultCutoffEpochSec
import com.noop.ui.designsystem.formatSpacetimeClockHm
import com.noop.ui.designsystem.fractionOf
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.rrProvenanceLine
import com.noop.ui.designsystem.rrTruncationNotice
import com.noop.ui.designsystem.rrYDomain
import com.noop.ui.designsystem.snapTimelineCutoffEpochSec
import com.noop.data.LocalBiometricHistoryProvenance
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.domain.logicalDayNow
import com.noop.ui.today.Circadian36hWindow
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.SampleDayRecord
import com.noop.ui.today.PaginatedRrResult
import com.noop.ui.today.TodayTimeStreamEngine
import com.noop.ui.today.buildCircadian36hWindow
import com.noop.ui.today.buildTimeline36hEvidence
import com.noop.ui.today.buildTimeline36hModel
import com.noop.ui.today.circadianStageToDrawn
import com.noop.ui.today.loadCircadian36hWindow
import com.noop.ui.today.mapCircadianSleepStage
import com.noop.ui.today.rememberTodaySnapshot
import com.noop.ui.today.resolveMatchedTodaySnapshot
import com.noop.ui.today.timelineHrGapFraction
import com.noop.ui.today.timelineHrStride
import com.noop.ui.today.todayIoDispatcher
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.twin.GoosePiezoSynth
import com.noop.ui.twin.rememberTodayClockEpochSec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToLong
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class Timeline36hUiModel(
    val isLoading: Boolean,
    val selectedDate: LocalDate,
    val model: SpacetimeSeamModel?,
    val hrPlot: PlotSpec?,
    val sleepPlot: PlotSpec?,
    val pkPlot: PlotSpec?,
    val cutoffRule: ScaleSpec?,
    val cutoffSlice: BedtimeGuillotineSlice?,
    val cutoffEpochSec: Long,
    val defaultCutoffEpochSec: Long,
    val cutoffDrawerExpanded: Boolean,
    val evidence: List<Timeline36hEvidence>,
    val strapChrome: StrapStatusChrome,
    val provenanceNote: String?,
    val bedtimeCaffeineMg: Double = 0.0,
    val hrGapFraction: Float = 1f / 72f,
    val caffeine: TimelineCaffeineFacts? = null,
)

sealed interface Timeline36hEvent {
    data object Back : Timeline36hEvent
    data object ToggleCutoffDrawer : Timeline36hEvent
    data class SetCutoffEpochSec(val epochSec: Long) : Timeline36hEvent
    data object ResetCutoff : Timeline36hEvent
    data class SelectScale(val scale: SpacetimeScale) : Timeline36hEvent
    data object OpenRrOscilloscope : Timeline36hEvent
    data object OpenStrapHub : Timeline36hEvent
}

@Immutable
data class RrOscilloscopeUiModel(
    val isLoading: Boolean,
    val selectedDate: LocalDate,
    val hourOffset: Int,
    val windowStartEpochSec: Long,
    val windowClockLabel: String,
    val intervalsModel: RrIntervalsModel?,
    val compareTrace: MicroNightTrace?,
    val compareEnabled: Boolean,
    val facts: RrAutonomicFacts?,
    val provenanceLine: String,
    val truncationNotice: String?,
    val rrPlot: PlotSpec?,
    val stagePlot: PlotSpec?,
    val isPlaying: Boolean,
    val pulseActive: Boolean,
    val playbackOutput: RrPlaybackOutput,
    val canStepForward: Boolean = true,
    val zone: ZoneId = GooseSessionClocks.current().zone,
    val playbackOffsetSec: Double? = null,
    val skippingGapSec: Double? = null,
) {
    val unavailable: String? get() = when {
        isLoading || intervalsModel == null -> "Reading beat intervals"
        intervalsModel.provenance.truncated -> "R-R read incomplete"
        intervalsModel.trace.beats.isEmpty() -> "No beats in this hour"
        else -> null
    }
    val canCompare: Boolean get() = unavailable == null && !compareTrace?.beats.isNullOrEmpty()
}

sealed interface RrOscilloscopeEvent {
    data object OpenSleepNight : RrOscilloscopeEvent
    data object Back : RrOscilloscopeEvent
    data class StepHour(val delta: Int) : RrOscilloscopeEvent
    data object ToggleCompare : RrOscilloscopeEvent
    data object CyclePlaybackOutput : RrOscilloscopeEvent
    data object TogglePlayPause : RrOscilloscopeEvent
    data object StopPlayback : RrOscilloscopeEvent
    data class SetScrubOffset(val offsetSec: Double?) : RrOscilloscopeEvent
}

internal data class RrScheduledOriginBeat(
    val isPrimary: Boolean,
    val offsetSec: Double,
    val delayFromOriginMs: Long,
    val gapBeforeSec: Double?,
)

internal fun buildMonotonicOriginSchedule(
    beats: List<MicroRrBeat>,
    startOffsetSec: Double,
    isPrimary: Boolean,
): List<RrScheduledOriginBeat> {
    val scheduled = RrPlayback.schedule(beats, startOffsetSec)
    if (scheduled.isEmpty()) return emptyList()
    var elapsedMs = 0L
    return scheduled.map { beat ->
        elapsedMs += beat.waitMs
        RrScheduledOriginBeat(
            isPrimary = isPrimary,
            offsetSec = beat.offsetSec,
            delayFromOriginMs = elapsedMs,
            gapBeforeSec = if (beat.afterGap) beat.offsetSec - beats[beat.beatIndex - 1].offsetSec else null,
        )
    }
}

/**
 * Single monotonic-origin dual-stream R-R playback loop (`P1-R2-4`, matches iOS `GooseRRPlayback.play`).
 * Primary and compare beats step from one `originMs`, aligning mid-play compare toggles without drift.
 */
internal suspend fun runUnifiedRrPlayback(
    primaryBeats: List<MicroRrBeat>,
    compareBeats: List<MicroRrBeat>?,
    startOffsetSec: Double,
    isCompareEnabled: () -> Boolean,
    isPlaying: () -> Boolean,
    nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
    sleepMs: suspend (Long) -> Unit = { delay(it) },
    onPrimaryGap: (Double?) -> Unit = {},
    onBeat: (isPrimary: Boolean, offsetSec: Double) -> Unit,
) {
    val primary = buildMonotonicOriginSchedule(primaryBeats, startOffsetSec, isPrimary = true)
    val endDelayMs = primary.lastOrNull()?.delayFromOriginMs ?: return
    val compare = compareBeats?.let { buildMonotonicOriginSchedule(it, startOffsetSec, isPrimary = false) }.orEmpty()
    @Suppress("UNUSED_VARIABLE") val unusedNow = nowElapsedMs
    var elapsedNow = 0L
    var primaryIdx = 0
    var compareIdx = 0
    while (currentCoroutineContext().isActive && isPlaying()) {
        if (!isCompareEnabled()) {
            while (compareIdx < compare.size && compare[compareIdx].delayFromOriginMs <= elapsedNow) {
                compareIdx++
            }
        }
        val nextPrimary = primary.getOrNull(primaryIdx)
        val nextCompare = if (isCompareEnabled()) {
            while (compareIdx < compare.size && compare[compareIdx].delayFromOriginMs < elapsedNow) {
                compareIdx++
            }
            compare.getOrNull(compareIdx)
        } else {
            null
        }
        val pickPrimary = when {
            nextPrimary == null -> false
            nextCompare == null -> true
            else -> nextPrimary.delayFromOriginMs <= nextCompare.delayFromOriginMs
        }
        val next = if (pickPrimary) nextPrimary else nextCompare
        if (next == null || next.delayFromOriginMs > endDelayMs) break
        val waitMs = (next.delayFromOriginMs - elapsedNow).coerceAtLeast(0L)
        if (waitMs > 0L) {
            sleepMs(waitMs)
            elapsedNow += waitMs
        }
        if (!currentCoroutineContext().isActive || !isPlaying()) break
        if (pickPrimary) {
            primaryIdx++
        } else {
            compareIdx++
            if (!isCompareEnabled()) continue
        }
        onBeat(next.isPrimary, next.offsetSec)
        // Keep the last measured beat on screen throughout the scheduled pause.
        // Comparison pulses must neither start nor clear the primary notice.
        if (pickPrimary) onPrimaryGap(primary.getOrNull(primaryIdx)?.gapBeforeSec)
    }
}

private fun stageLaneValue(stage: MicroSleepStage): Double? = when (stage) {
    MicroSleepStage.Deep -> 0.0
    MicroSleepStage.Rem -> 1.0
    MicroSleepStage.Light -> 2.0
    MicroSleepStage.Awake -> 3.0
    MicroSleepStage.Unknown -> null
}

@Composable
internal fun rememberTimeline36hPresenter(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    isSample: Boolean,
    onClose: () -> Unit,
    onOpenTrends: (SpacetimeTrendWindow) -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    onOpenRrOscilloscope: () -> Unit,
    onOpenStrapHub: () -> Unit,
): Pair<Timeline36hUiModel, (Timeline36hEvent) -> Unit> {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val zone = GooseSessionClocks.current().zone
    val today = logicalDayNow(zone)
    val isToday = selectedDate == today
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val days by viewModel.recentDays.collectAsStateWithLifecycle()
    val activeStrapId by viewModel.authoritativeDeviceIdFlow.collectAsStateWithLifecycle()
    val strapChrome by viewModel.strapStatusChrome.collectAsStateWithLifecycle()

    val key = rememberTodaySnapshotKey(viewModel, selectedDate, today, zone, activeStrapId)
    val expectedKey = remember(selectedDate, zone.id, key.coreRevision, key.readerScope, activeStrapId) {
        resolveTodayExpectedDatasetKey(activeStrapId, selectedDate, zone, key)
    }
    val (rawSnapshot, _) = rememberTodaySnapshot(viewModel, selectedDate, today, isToday, zone, activeStrapId, false, key, expectedKey)
    val matchedSnapshot = resolveMatchedTodaySnapshot(rawSnapshot, selectedDate, expectedKey)
    val cachedCircadian = matchedSnapshot?.circadian36h
    val initialSampleCircadian = remember(context, selectedDate, zone, isSample, isToday, cachedCircadian) {
        if (!isSample || cachedCircadian != null) {
            null
        } else {
            val anchor = if (isToday) GooseSessionClocks.current().nowSec() else selectedDate.plusDays(1).atStartOfDay(zone).toEpochSecond()
            com.noop.ui.today.buildSampleCircadian36hWindow(
                context = context,
                anchorEpochSec = anchor,
                isHistorical = !isToday,
                zone = zone,
                selectedDate = selectedDate,
            )
        }
    }
    var loadedCircadian by remember(selectedDate, zone, coreRevision, key.readerScope, isSample) {
        mutableStateOf<Circadian36hWindow?>(initialSampleCircadian)
    }
    var loadedPkDoses by remember(selectedDate, zone, coreRevision, key.readerScope) {
        mutableStateOf<List<com.noop.biohack.pk.PkDoseInput>>(emptyList())
    }
    var loadedMealEpochs by remember(selectedDate, zone, coreRevision, key.readerScope) {
        mutableStateOf<List<Long>>(emptyList())
    }
    var loadedCaffeineSpec by remember(selectedDate, zone, coreRevision, key.readerScope) {
        mutableStateOf<PkCompoundSpec?>(null)
    }
    var loadedBedtimeSec by remember(selectedDate, zone, coreRevision, key.readerScope) {
        mutableStateOf<Long?>(null)
    }

    LaunchedEffect(selectedDate, zone, coreRevision, key.readerScope, cachedCircadian, isSample) {
        val snapshotDoses = matchedSnapshot?.let { (it.dayPkDoses + it.historyPkDoses).distinctBy { d -> d.id } }.orEmpty()
        if (cachedCircadian != null && (!isSample || snapshotDoses.isNotEmpty())) return@LaunchedEffect
        val anchor = if (isToday) GooseSessionClocks.current().nowSec() else selectedDate.plusDays(1).atStartOfDay(zone).toEpochSecond()
        withContext(todayIoDispatcher) {
            var resolvedDoses = snapshotDoses
            var resolvedMeals = matchedSnapshot?.dayMealEpochsSec.orEmpty()
            var resolvedBedtime = matchedSnapshot?.bedtimeEpochSec
            if (isSample && resolvedDoses.isEmpty()) {
                val fixture = GooseSampleSandbox.fixtureFor(context, selectedDate, zone)
                val pkLoader = com.noop.biohack.PkSnapshotLoader(
                    fixture.biohackStore,
                    com.noop.ui.today.SamplePkTelemetrySource(fixture),
                    todayIoDispatcher,
                )
                val pkSnap = runCatchingCancellable { pkLoader.load24hSnapshot(selectedDate, zone) }.getOrNull()
                if (pkSnap != null) {
                    loadedCaffeineSpec = PkCaffeineOnBoard.specIn(pkSnap.allCompounds)
                    resolvedDoses = (pkSnap.todayDoses.map { it.toPkDoseInput() } +
                        pkSnap.doseInputsByCompoundId.values.flatten()).distinctBy { it.id }
                    if (resolvedMeals.isEmpty()) resolvedMeals = pkSnap.mealEpochsSec
                    if (resolvedBedtime == null) resolvedBedtime = pkSnap.plannedBedtimeEpochSec
                }
            }
            val circadianWindow = cachedCircadian ?: runCatchingCancellable {
                loadCircadian36hWindow(
                    context = context,
                    viewModel = viewModel,
                    anchorEpochSec = anchor,
                    isHistorical = !isToday,
                    zone = zone,
                    preloadedDoses = resolvedDoses,
                    preloadedMealEpochsSec = resolvedMeals,
                    selectedDate = selectedDate,
                    isSample = isSample,
                )
            }.getOrElse {
                buildCircadian36hWindow(anchor, emptyList(), emptyList(), emptyList(), isHistorical = !isToday)
            }
            loadedPkDoses = resolvedDoses
            loadedMealEpochs = resolvedMeals
            loadedBedtimeSec = resolvedBedtime
            loadedCircadian = circadianWindow
        }
    }

    var localProvenance by remember(context, isSample) { mutableStateOf(LocalBiometricHistoryProvenance()) }
    LaunchedEffect(strapChrome.syncAtForStatus, coreRevision, days, isSample) {
        if (isSample) {
            localProvenance = LocalBiometricHistoryProvenance()
            return@LaunchedEffect
        }
        val syncAt = strapChrome.syncAtForStatus?.takeIf { it > 0L }
        localProvenance = if (syncAt != null) {
            LocalBiometricHistoryProvenance()
        } else {
            GooseIntakeGateway.readLocalHistoryProvenance(context, viewModel, days)
        }
    }
    val provenanceNote = remember(strapChrome.syncAtForStatus, localProvenance, dates, zone, isSample) {
        if (isSample) {
            null
        } else {
            GooseSourceLabel.formatLocalHistoryOfflineNote(
                lastSyncEpochSec = strapChrome.syncAtForStatus,
                hasLocalHistory = localProvenance.hasLocalHistory,
                isImported = localProvenance.isImported,
                latestDayLabel = localProvenance.formatFallbackTimeLabel(dates, zone),
            )
        }
    }

    val circadian = cachedCircadian ?: loadedCircadian
    val effectiveDoses = remember(matchedSnapshot, loadedPkDoses) {
        (matchedSnapshot?.let { s -> (s.dayPkDoses + s.historyPkDoses).takeIf { it.isNotEmpty() } } ?: loadedPkDoses)
            .distinctBy { it.id }
    }
    val effectiveMeals = remember(matchedSnapshot, loadedMealEpochs) {
        matchedSnapshot?.dayMealEpochsSec?.takeIf { it.isNotEmpty() } ?: loadedMealEpochs
    }
    val effectiveBedtime = matchedSnapshot?.bedtimeEpochSec ?: loadedBedtimeSec
    val model = remember(circadian, effectiveDoses, effectiveMeals, effectiveBedtime, zone, tokens, GooseCompoundColors.places) {
        circadian?.let {
            buildTimeline36hModel(
                window = it,
                doses = effectiveDoses,
                mealEpochsSec = effectiveMeals,
                plannedBedtimeEpochSec = effectiveBedtime,
                zone = zone,
                tokens = tokens,
            )
        }
    }

    val dayWindow = remember(selectedDate, zone) { BiologicalDayWindow.of(selectedDate, zone) }
    val defaultCutoffSec = dayWindow.resolveBedtime(effectiveBedtime, zone)
    var cutoffEpochSec by rememberSaveable(selectedDate, defaultCutoffSec) { mutableLongStateOf(defaultCutoffSec) }
    var cutoffDrawerExpanded by rememberSaveable(selectedDate) { mutableStateOf(false) }

    val caffeineSpec = matchedSnapshot?.caffeineSpec ?: loadedCaffeineSpec ?: PkCaffeineOnBoard.specIn(emptyList())
    var caffeineFacts by remember(dayWindow, defaultCutoffSec, effectiveDoses, effectiveMeals, caffeineSpec) {
        mutableStateOf<TimelineCaffeineFacts?>(null)
    }
    LaunchedEffect(dayWindow, defaultCutoffSec, effectiveDoses, effectiveMeals, caffeineSpec) {
        caffeineFacts = withContext(todayIoDispatcher) {
            runCatchingCancellable {
                timelineCaffeineFacts(dayWindow, defaultCutoffSec, effectiveDoses, effectiveMeals, caffeineSpec,
                    GooseSessionClocks.current().nowSec())
            }.getOrNull()
        }
    }
    val cachedCaffeineSeries = remember(
        model?.windowStartEpochSec,
        model?.windowDurationSec,
        effectiveDoses,
        effectiveMeals,
        caffeineSpec,
    ) {
        model?.let { m ->
            CachedTimelineCaffeineSeries.build(
                windowStartEpochSec = m.windowStartEpochSec,
                windowDurationSec = m.windowDurationSec,
                doses = effectiveDoses,
                mealEpochsSec = effectiveMeals,
                caffeine = caffeineSpec,
            )
        }
    }
    val cutoffProjection = remember(model, effectiveDoses, effectiveMeals, cutoffEpochSec, caffeineSpec, cachedCaffeineSeries) {
        evaluateTimelineCutoffCaffeineState(
            model = model,
            doses = effectiveDoses,
            mealEpochsSec = effectiveMeals,
            cutoffEpochSec = cutoffEpochSec,
            caffeine = caffeineSpec,
            cachedSeries = cachedCaffeineSeries,
        )
    }
    val cutoffSlice = cutoffProjection.cutoffSlice
    val bedtimeCaffMg = cutoffProjection.bedtimeCaffeineMg

    val evidence = remember(matchedSnapshot?.day, days, selectedDate) {
        buildTimeline36hEvidence(matchedSnapshot?.day, days, selectedDate)
    }

    val (hrPlot, sleepPlot, pkPlot, cutoffRule) = remember(model, circadian, cutoffEpochSec, defaultCutoffSec, effectiveDoses, effectiveMeals) {
        if (model == null || circadian == null) {
            listOf(null, null, null, null).let { QuadPlot(null, null, null, null) }
        } else {
            val winStartMs = model.windowStartEpochSec * 1000L
            val winEndMs = (model.windowStartEpochSec + model.windowDurationSec) * 1000L
            val domain = winStartMs..winEndMs
            val nowMs = (model.windowStartEpochSec + (model.nowFraction.toDouble() * model.windowDurationSec).roundToLong()) * 1000L
            val bedDefaultMs = defaultCutoffSec * 1000L
            val cutoffMs = cutoffEpochSec * 1000L

            val commonMarkers = buildList {
                if (nowMs in domain) {
                    add(PlotSpec.VerticalMarker(nowMs, "Now", Signal.Warning, dashed = false, pillAtTop = true))
                }
                if (bedDefaultMs in domain) {
                    add(PlotSpec.VerticalMarker(bedDefaultMs, "Bed", Signal.Sleep, dashed = true, pillAtTop = true))
                }
                if (cutoffMs in domain && kotlin.math.abs(cutoffEpochSec - defaultCutoffSec) >= 60L) {
                    add(PlotSpec.VerticalMarker(cutoffMs, "Cutoff", Signal.Strain, dashed = false, pillAtTop = true))
                }
                model.nadirFraction?.let { nf ->
                    val nadirMs = (model.windowStartEpochSec + (nf.toDouble() * model.windowDurationSec).roundToLong()) * 1000L
                    if (nadirMs in domain) add(PlotSpec.VerticalMarker(nadirMs, GooseGlossary.HR_NADIR, Signal.Recovery, dashed = true))
                }
            }

            // Lane 1: Heart Rate Line Plot
            val hrGapFrac = timelineHrGapFraction(circadian, timelineHrStride(circadian.hrSamples.size))
            val hrRuns = com.noop.ui.designsystem.splitHrRunsAtGaps(model.hrSamples, hrGapFrac)
            val hrSamples = buildList {
                hrRuns.forEachIndexed { idx, run ->
                    if (idx > 0) {
                        val prevLast = run.firstOrNull()?.first ?: 0f
                        val prevMs = (model.windowStartEpochSec + (prevLast.toDouble() * model.windowDurationSec).roundToLong()) * 1000L
                        add(PlotSpec.Sample(prevMs - 1L, null))
                    }
                    run.forEach { (frac, bpm) ->
                        val ms = (model.windowStartEpochSec + (frac.toDouble() * model.windowDurationSec).roundToLong()) * 1000L
                        add(PlotSpec.Sample(ms, bpm.toDouble()))
                    }
                }
            }
            val hrBpmVals = model.hrSamples.map { it.second.toDouble() }.filter { it.isFinite() }
            val hrMin = (hrBpmVals.minOrNull() ?: 45.0).coerceAtLeast(35.0)
            val hrRawMax = (hrBpmVals.maxOrNull() ?: 130.0).coerceAtLeast(hrMin + 20.0)
            val hrHeadroom = ((hrRawMax - hrMin) * 0.14).coerceAtLeast(6.0)
            val hrSpec = PlotSpec(
                mode = PlotSpec.Mode.Line,
                domain = domain,
                lanes = listOf(PlotSpec.Lane("hr", Signal.Strain, hrSamples, highMarkerFloor = 135.0)),
                spoken = "Heart rate across 36 hours",
                id = "timeline_hr",
                values = hrMin..(hrRawMax + hrHeadroom),
                height = 120.dp,
                markers = commonMarkers,
                axisFormat = PlotSpec.AxisFormat.Clock24h,
                pinCursorOnRelease = true,
            )

            // Lane 2: Sleep Stages Plot
            val stageSamples = buildList {
                model.sleepSegments.forEach { seg ->
                    val y = stageLaneValue(seg.stage)
                    val sMs = (model.windowStartEpochSec + (seg.startFraction.toDouble() * model.windowDurationSec).roundToLong()) * 1000L
                    val eMs = (model.windowStartEpochSec + (seg.endFraction.toDouble() * model.windowDurationSec).roundToLong()) * 1000L
                    if (y != null && eMs > sMs) {
                        add(PlotSpec.Sample(sMs, y))
                        add(PlotSpec.Sample(eMs, y))
                    } else if (eMs > sMs) {
                        add(PlotSpec.Sample(sMs, null))
                    }
                }
            }
            val sleepSpec = PlotSpec(
                mode = PlotSpec.Mode.Stage,
                domain = domain,
                lanes = listOf(PlotSpec.Lane("sleep", Signal.Sleep, stageSamples)),
                spoken = "Sleep stages across 36 hours",
                id = "timeline_sleep",
                values = 0.0..3.5,
                height = 96.dp,
                markers = commonMarkers,
                axisLabels = false,
                pinCursorOnRelease = true,
            )

            // Lane 3: the pharmacokinetic clearance line of each logged dose in its compound's colour, the lead one with its band.
            val leadTraj = model.pkTrajectories.firstOrNull { it.isPrimary } ?: model.pkTrajectories.firstOrNull()
            val pkLanes = model.pkTrajectories.map { traj ->
                val count = traj.normalizedSamples.size.coerceAtLeast(2)
                fun atMs(idx: Int): Long {
                    val frac = idx.toDouble() / (count - 1).toDouble()
                    return (model.windowStartEpochSec + (frac * model.windowDurationSec).roundToLong()) * 1000L
                }
                PlotSpec.Lane(
                    id = traj.id,
                    signal = Signal.Neutral,
                    samples = traj.normalizedSamples.mapIndexed { idx, v -> PlotSpec.Sample(atMs(idx), v.toDouble()) },
                    endpoint = true,
                    colorOverride = traj.color,
                    envelope = if (traj === leadTraj && traj.normalizedSamples.size >= 2) {
                        PlotSpec.EnvelopeBand(
                            points = traj.normalizedSamples.mapIndexed { idx, v ->
                                PlotSpec.BandPoint(atMs(idx), (v * 0.86).coerceAtLeast(0.0), (v * 1.14).coerceAtMost(1.0))
                            },
                            signal = Signal.Neutral,
                            alpha = 0.16f,
                        )
                    } else null,
                )
            }
            val pkSpec = PlotSpec(
                mode = PlotSpec.Mode.Line,
                domain = domain,
                lanes = pkLanes,
                spoken = "Compound clearance forecast across 36 hours",
                id = "timeline_pk",
                // Reserve top headroom (~20% above 1.14 envelope peak) so HR Nadir label never intersects curves.
                values = 0.0..1.45,
                height = 112.dp,
                eventEpochMs = model.events.map {
                    (model.windowStartEpochSec + (it.xFraction.toDouble() * model.windowDurationSec).roundToLong()) * 1000L
                },
                markers = commonMarkers,
                axisFormat = PlotSpec.AxisFormat.RelativeHours(nowMs),
                pinCursorOnRelease = true,
            )

            // Bedtime Cutoff ScaleSpec(PillRuler) — step 300s satisfies step % 4 == 0
            val minFrac = if (model.nowFraction in 0.05f..0.90f) maxOf(model.nowFraction + 0.04f, 0.52f) else 0.60f
            val minCutoffSec = snapTimelineCutoffEpochSec(
                model.windowStartEpochSec + (minFrac.toDouble() * model.windowDurationSec).roundToLong(),
            )
            val maxCutoffSec = snapTimelineCutoffEpochSec(
                model.windowStartEpochSec + (0.96 * model.windowDurationSec).roundToLong(),
            ).coerceAtLeast(minCutoffSec + 300L)
            val clampedVal = clampSnappedCutoffEpochSec(model, cutoffEpochSec).coerceIn(minCutoffSec, maxCutoffSec)
            val ruler = ScaleSpec(
                mode = ScaleSpec.Mode.PillRuler,
                axis = ScaleSpec.Axis.Horizontal,
                min = minCutoffSec,
                max = maxCutoffSec,
                value = clampedVal,
                step = 300L, // 5 min steps (divisible by 4 for 0.25x fine gear)
                id = "bedtime_cutoff",
                label = "Bedtime cutoff",
                display = formatSpacetimeClockHm(clampedVal, zone),
                spoken = "Bedtime cutoff at ${formatSpacetimeClockHm(clampedVal, zone)}",
            )

            QuadPlot(hrSpec, sleepSpec, pkSpec, ruler)
        }
    }

    val uiModel = Timeline36hUiModel(
        isLoading = model == null || circadian == null,
        selectedDate = selectedDate,
        model = model,
        hrPlot = hrPlot,
        sleepPlot = sleepPlot,
        pkPlot = pkPlot,
        cutoffRule = cutoffRule,
        cutoffSlice = cutoffSlice,
        cutoffEpochSec = cutoffEpochSec,
        defaultCutoffEpochSec = defaultCutoffSec,
        cutoffDrawerExpanded = cutoffDrawerExpanded,
        evidence = evidence,
        strapChrome = strapChrome,
        provenanceNote = provenanceNote,
        bedtimeCaffeineMg = bedtimeCaffMg,
        caffeine = caffeineFacts,
        hrGapFraction = circadian?.let { timelineHrGapFraction(it, timelineHrStride(it.hrSamples.size)) } ?: (1f / 72f),
    )

    val onEvent: (Timeline36hEvent) -> Unit = { event ->
        when (event) {
            Timeline36hEvent.Back -> onClose()
            Timeline36hEvent.ToggleCutoffDrawer -> cutoffDrawerExpanded = !cutoffDrawerExpanded
            is Timeline36hEvent.SetCutoffEpochSec -> {
                cutoffEpochSec = model?.let { clampSnappedCutoffEpochSec(it, event.epochSec) }
                    ?: snapTimelineCutoffEpochSec(event.epochSec)
            }
            Timeline36hEvent.ResetCutoff -> cutoffEpochSec = defaultCutoffSec
            is Timeline36hEvent.SelectScale -> when (event.scale) {
                SpacetimeScale.H1 -> onOpenRrOscilloscope()
                SpacetimeScale.H36 -> Unit
                SpacetimeScale.D21 -> onOpenTrends(SpacetimeTrendWindow.D21)
                SpacetimeScale.D90 -> onOpenTrends(SpacetimeTrendWindow.D90)
            }
            Timeline36hEvent.OpenRrOscilloscope -> onOpenRrOscilloscope()
            Timeline36hEvent.OpenStrapHub -> onOpenStrapHub()
        }
    }

    return uiModel to onEvent
}

private data class QuadPlot(
    val hr: PlotSpec?,
    val sleep: PlotSpec?,
    val pk: PlotSpec?,
    val rule: ScaleSpec?,
)

data class TimelineCaffeineFacts(
    val bedtimeEpochSec: Long,
    val latestEpochSec: Long?,
    val doseMg: Double?,
    val thresholdMg: Double?,
    val halfLifeHours: Double?,
    val atBedMg: Double?,
    val passed: Boolean,
)

/** Model the last oral size on its own. CorePk.curve and Today use the same Swift solver. */
internal fun timelineCaffeineFacts(
    day: BiologicalDayWindow, bed: Long, doses: List<PkDoseInput>, meals: List<Long>,
    spec: PkCompoundSpec, nowSec: Long,
): TimelineCaffeineFacts {
    val known = doses.distinctBy { it.id }.filter {
        it.takenAtEpochSec < day.endEpochSec && it.takenAtEpochSec <= nowSec &&
            ClinicalCatalog.findByIdOrAlias(it.compoundId)?.id == spec.id
    }
    fun massMg(dose: PkDoseInput): Double? = when {
        dose.doseUnknown || dose.isUnreadable -> null
        dose.quantity.family == UnitFamily.MASS -> dose.quantity.toCanonical()
        dose.quantity.family == UnitFamily.VOLUME -> dose.heldMg
        else -> null
    }?.takeIf { it.isFinite() && it > 0.0 }
    val dose = known.filter { it.route == Route.ORAL }.maxByOrNull { it.takenAtEpochSec }
    val mg = dose?.let(::massMg)
    val threshold = spec.bedtimeCautionCanonicalMg
    val latest = if (dose != null && mg != null && threshold != null) {
        val start = dose.takenAtEpochSec
        val curve = PkEngine.evaluateCurve(spec, listOf(dose), start, start + 60L, stepSec = 60L,
            mealEpochsSec = meals, clearBelowThresholdCanonical = threshold)
        (curve as? PkCurveResult.SystemicMassCurve)?.clearBelowThresholdEpochSec
            ?.takeIf { it > start }?.let { bed - (it - start) }?.takeIf { it >= day.startEpochSec }
    } else null
    val unknown = known.any { it.takenAtEpochSec in (bed - PkCaffeineOnBoard.LOOKBACK_SEC)..bed && massMg(it) == null }
    val atBed = if (unknown) null else PkCaffeineOnBoard.atEpochMg(known, meals, bed, spec)
    return TimelineCaffeineFacts(bed, latest, mg, threshold, dose?.overrideHalfLifeHours ?: spec.halfLifeHours,
        atBed, latest != null && latest < nowSec)
}

internal data class TimelineCutoffCaffeineState(
    val effectiveCutoffEpochSec: Long,
    val cutoffSlice: BedtimeGuillotineSlice?,
    val bedtimeCaffeineMg: Double,
)

/**
 * Pre-sampled 1-minute caffeine curve across the 36h Timeline window (`pk.levels`, ADR-002), built once per data/window
 * change so finger steps on the 5-minute cutoff ruler read from memory without crossing JNI on each drag step.
 *
 * When a dose lies inside the rolling 72h lookback edge `[windowStart - 72h, windowEnd - 72h]` or a query falls off the
 * 60-second grid, [atOrNull] yields `null` so [evaluateTimelineCutoffCaffeineState] asks `pk.caffeineOnBoard` for that
 * exact instant.
 */
internal class CachedTimelineCaffeineSeries private constructor(
    private val startEpochSec: Long,
    private val stepSec: Long,
    private val valuesMg: DoubleArray,
    private val earliestDoseEpochSec: Long?,
) {
    fun atOrNull(epochSec: Long): Double? {
        if (epochSec < startEpochSec) return null
        val offset = epochSec - startEpochSec
        if (offset % stepSec != 0L) return null
        val idx = (offset / stepSec).toInt()
        if (idx !in valuesMg.indices) return null
        if (earliestDoseEpochSec != null && earliestDoseEpochSec < epochSec - PkCaffeineOnBoard.LOOKBACK_SEC) {
            return null
        }
        return valuesMg[idx].takeIf { it.isFinite() }?.coerceAtLeast(0.0)
    }

    companion object {
        private const val STEP_SEC = 60L

        fun build(
            windowStartEpochSec: Long,
            windowDurationSec: Long,
            doses: List<PkDoseInput>,
            mealEpochsSec: List<Long>,
            caffeine: PkCompoundSpec,
        ): CachedTimelineCaffeineSeries? {
            if (windowDurationSec <= 0L || windowDurationSec > 96L * 3_600L) return null
            val windowEndEpochSec = windowStartEpochSec + windowDurationSec
            val minLookback = windowStartEpochSec - PkCaffeineOnBoard.LOOKBACK_SEC
            val catalogId = ClinicalCatalog.CAFFEINE.id
            val active = doses
                .distinctBy { it.id }
                .filter { d ->
                    !d.doseUnknown &&
                        ClinicalCatalog.findByIdOrAlias(d.compoundId)?.id == catalogId &&
                        (d.quantity.family == caffeine.unitFamily ||
                            (d.quantity.family == UnitFamily.VOLUME && caffeine.unitFamily == UnitFamily.MASS && (d.heldMg ?: 0.0) > 0.0)) &&
                        d.takenAtEpochSec in minLookback..windowEndEpochSec
                }
            val count = ((windowDurationSec / STEP_SEC) + 1L).toInt()
            if (count <= 0) return null
            if (active.isEmpty()) {
                return CachedTimelineCaffeineSeries(windowStartEpochSec, STEP_SEC, DoubleArray(count), null)
            }
            val grid = LongArray(count) { i -> windowStartEpochSec + i * STEP_SEC }
            val levels = try {
                PkEpochSeries.levels(caffeine, active, grid, mealEpochsSec)
            } catch (_: RuntimeException) {
                return null
            }
            if (levels.size != count) return null
            val earliest = active.minOfOrNull { it.takenAtEpochSec }
            return CachedTimelineCaffeineSeries(windowStartEpochSec, STEP_SEC, levels, earliest)
        }
    }
}

/**
 * The one evaluation behind the 36h Timeline's `At cutoff` readout: the logged doses, deduplicated, at the clamped
 * cutoff instant (`pk.*`, ADR-002). Uses [cachedSeries] (solved once for the window via `pk.levels`) on aligned finger
 * drag steps and falls back to `TodayTimeStreamEngine.evaluateCaffeineAtEpochMg` (`pk.caffeineOnBoard`) otherwise.
 */
internal fun evaluateTimelineCutoffCaffeineState(
    model: SpacetimeSeamModel?,
    doses: List<PkDoseInput>,
    mealEpochsSec: List<Long>,
    cutoffEpochSec: Long,
    caffeine: PkCompoundSpec,
    cachedSeries: CachedTimelineCaffeineSeries? = null,
): TimelineCutoffCaffeineState {
    val dedupedDoses = doses.distinctBy { it.id }
    val effectiveCutoffEpochSec = model?.let { clampSnappedCutoffEpochSec(it, cutoffEpochSec) } ?: cutoffEpochSec
    val rawSlice = model?.let { m ->
        GooseBedtimeSliceEvaluator.evaluate(m, m.fractionOf(effectiveCutoffEpochSec))
    }
    val baselineMg = cachedSeries?.atOrNull(effectiveCutoffEpochSec)
        ?: TodayTimeStreamEngine.evaluateCaffeineAtEpochMg(
            doses = dedupedDoses,
            mealEpochsSec = mealEpochsSec,
            evalEpochSec = effectiveCutoffEpochSec,
            caffeine = caffeine,
        )
    val unifiedSlice = if (rawSlice != null &&
        (rawSlice.compoundShortName.equals("Caffeine", ignoreCase = true) ||
            model?.pkTrajectories?.firstOrNull { it.isPrimary }?.id == ClinicalCatalog.CAFFEINE.id)
    ) {
        rawSlice.copy(amount = baselineMg)
    } else {
        rawSlice
    }
    return TimelineCutoffCaffeineState(
        effectiveCutoffEpochSec = effectiveCutoffEpochSec,
        cutoffSlice = unifiedSlice,
        bedtimeCaffeineMg = baselineMg,
    )
}

private fun PaginatedRrResult.toReadModel(): RrPaginatedRead = RrPaginatedRead(
    rows = rows.map { it.ts to it.rrMs.toDouble() },
    fromEpochSec = fromEpochSec,
    toEpochSec = toEpochSec,
    truncated = truncated,
    hitMaxRowsCap = hitMaxRowsCap,
)

private data class LoadedRrHour(
    val read: RrPaginatedRead,
    val rawHr: List<Pair<Long, Double>>,
    val epochs: List<MicroSleepEpoch>,
    val compare: MicroNightTrace?,
)

/** The in-memory preview records only the end of sleep. Keep its own prior night
 * alongside it so stepping never re-anchors the fixture or consults a live store. */
internal data class SandboxRrNights(val primary: SampleDayRecord, val prior: SampleDayRecord?) {
    val startSec: Long get() = primary.sleepEndSec - 3_600L

    fun comparison(start: Long, title: String): MicroNightTrace? {
        val previous = prior ?: return null
        if (start >= primary.sleepEndSec || start + 3_600L <= primary.sleepStartSec) return null
        val aligned = previous.sleepStartSec + (start - primary.sleepStartSec).coerceAtLeast(0L)
        val rows = previous.rrPointsMs.filter { (ts, _) -> ts in aligned until minOf(aligned + 3_600L, previous.sleepEndSec) }
        if (rows.size < 16) return null
        return GooseSpacetimeMicroEngine.buildFromRaw(
            title = title, subtitle = "Carbon: $title", windowStartSec = start,
            rawRr = rows.map { (ts, ms) -> (start + (ts - aligned)).toDouble() to ms },
            epochs = previous.epochsInHour(aligned), isDemo = true,
        )
    }
}

private fun SampleDayRecord.epochsInHour(start: Long) = sleepStages.mapNotNull { stage ->
    val from = maxOf(stage.startSec, start)
    val to = minOf(stage.endSec, start + 3_600L)
    if (to <= from) null else MicroSleepEpoch(
        (from - start).toDouble(), (to - from).toDouble(),
        circadianStageToDrawn(mapCircadianSleepStage(stage.stage)),
    )
}

/** The isolated sample has a fixed starting hour but still reads the actual strap store.
 * A live night opens one third of the way through sleep, on the preceding whole hour. */
internal fun rrInitialWindowStart(
    day: LocalDate,
    zone: ZoneId,
    variant: SampleVariant?,
    nightStart: Long?,
    nightEnd: Long?,
    nowSec: Long,
): Long {
    when (variant) {
        SampleVariant.base -> return day.atTime(2, 0).atZone(zone).toEpochSecond()
        SampleVariant.area5 -> return day.atTime(8, 0).atZone(zone).toEpochSecond()
        null -> Unit
    }
    fun civilHour(epochSec: Long) = Instant.ofEpochSecond(epochSec).atZone(zone)
        .truncatedTo(java.time.temporal.ChronoUnit.HOURS).toEpochSecond()
    if (nightStart != null && nightEnd != null && nightEnd > nightStart + 1_800L) {
        return civilHour(nightStart + (nightEnd - nightStart) / 3L)
    }
    val twoHoursAgo = civilHour(nowSec - 7_200L)
    return minOf(day.atTime(2, 0).atZone(zone).toEpochSecond(), twoHoursAgo)
}

@Composable
internal fun rememberRrOscilloscopePresenter(
    selectedDate: LocalDate,
    initialHourOffset: Int,
    viewModel: AppViewModel,
    isSample: Boolean,
    isModalOccluded: Boolean = false,
    initialWindowStartSec: Long? = null,
    onHourOffsetChanged: (Int) -> Unit,
    onOpenSleepNight: () -> Unit = {},
    onClose: () -> Unit,
): Pair<RrOscilloscopeUiModel, (RrOscilloscopeEvent) -> Unit> {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val dates = rememberGooseDateFormats()
    val zone = GooseSessionClocks.current().zone
    val today = logicalDayNow(zone)
    val isToday = selectedDate == today
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val activeStrapId by viewModel.authoritativeDeviceIdFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    val key = rememberTodaySnapshotKey(viewModel, selectedDate, today, zone, activeStrapId)
    val expectedKey = remember(selectedDate, zone.id, key.coreRevision, key.readerScope, activeStrapId) {
        resolveTodayExpectedDatasetKey(activeStrapId, selectedDate, zone, key)
    }
    val (rawSnapshot, _) = rememberTodaySnapshot(viewModel, selectedDate, today, isToday, zone, activeStrapId, false, key, expectedKey)
    val matchedSnapshot = resolveMatchedTodaySnapshot(rawSnapshot, selectedDate, expectedKey)

    // SampleShell uses a seeded database. isSample selects the separate in-memory preview.
    val filledSample = viewModel.noopApp.filledSample
    var sandbox by remember(selectedDate, zone, isSample, key.readerScope, coreRevision) {
        mutableStateOf<SandboxRrNights?>(null)
    }
    LaunchedEffect(selectedDate, zone, isSample, key.readerScope, coreRevision) {
        if (isSample) sandbox = withContext(todayIoDispatcher) {
            val fixture = GooseSampleSandbox.fixtureFor(context, selectedDate, zone)
            SandboxRrNights(fixture.anchorRecord, fixture.dayFor(selectedDate.minusDays(1)))
        }
    }
    val night = matchedSnapshot?.dayProfile?.mainNight
    var hourOffset by rememberSaveable(selectedDate, initialHourOffset, filledSample, isSample, activeStrapId) {
        mutableIntStateOf(initialHourOffset)
    }
    val baseWinStart = sandbox?.startSec ?: remember(selectedDate, zone, filledSample, isSample, activeStrapId, night) {
        rrInitialWindowStart(selectedDate, zone, filledSample?.variant, night?.startTs, night?.endTs,
            GooseSessionClocks.current().nowSec())
    }
    val window = remember(selectedDate, zone, initialWindowStartSec, baseWinStart, hourOffset) {
        TimelineAdapter.rrHour(RRHourQuery(selectedDate, zone, initialWindowStartSec ?: baseWinStart, hourOffset))
    }
    val activeWinStart = window.startEpochSec
    val nowEpochSec = rememberTodayClockEpochSec(active = true)
    val canStepForward = activeWinStart + 3_600L < nowEpochSec

    var loaded by remember(activeWinStart, activeStrapId, isSample, filledSample, key.readerScope, coreRevision, zone) { mutableStateOf<LoadedRrHour?>(null) }
    var compareEnabled by rememberSaveable(selectedDate) { mutableStateOf(false) }
    var playbackOutput by remember(isSample, filledSample) { mutableStateOf(GoosePlaybackOutputStore.load(context, isSample)) }
    var isPlaying by remember { mutableStateOf(false) }
    var pulseActive by remember { mutableStateOf(false) }
    var scrubOffsetSec by remember(activeWinStart) { mutableStateOf<Double?>(null) }
    var playbackOffsetSec by remember(activeWinStart) { mutableStateOf<Double?>(null) }
    var skippingGapSec by remember(activeWinStart) { mutableStateOf<Double?>(null) }
    var playbackJob by remember { mutableStateOf<Job?>(null) }
    var pulseJob by remember { mutableStateOf<Job?>(null) }

    val currentOutput by rememberUpdatedState(playbackOutput)

    fun stopAudio() {
        playbackOffsetSec = null
        skippingGapSec = null
        playbackJob?.cancel()
        playbackJob = null
        pulseJob?.cancel()
        pulseJob = null
        isPlaying = false
        pulseActive = false
        GoosePiezoSynth.stopAll()
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        stopAudio()
    }

    LaunchedEffect(isModalOccluded) {
        if (isModalOccluded) stopAudio()
    }

    DisposableEffect(Unit) {
        onDispose { stopAudio() }
    }

    val preview = sandbox
    LaunchedEffect(activeWinStart, activeStrapId, matchedSnapshot.takeUnless { isSample }, preview, isSample, filledSample, coreRevision, key.readerScope, zone) {
        stopAudio()
        if (isSample && preview == null) return@LaunchedEffect
        loaded = withContext(todayIoDispatcher) {
            val rrRead = if (!isSample && activeStrapId.isNotBlank()) {
                runCatchingCancellable {
                    viewModel.loadRrTimedComplete(
                        deviceId = activeStrapId,
                        fromEpochSec = activeWinStart,
                        toEpochSec = activeWinStart + 3_600L,
                    )
                }.getOrNull()
            } else null

            val fixtureRecord = preview?.primary

            val epochs = if (fixtureRecord != null) {
                fixtureRecord.epochsInHour(activeWinStart)
            } else {
                night?.stages.orEmpty().mapNotNull { st ->
                    val s0 = maxOf(st.start, activeWinStart)
                    val s1 = minOf(st.end, activeWinStart + 3_600L)
                    if (s1 <= s0) null else MicroSleepEpoch(
                        (s0 - activeWinStart).toDouble(),
                        (s1 - s0).toDouble(),
                        circadianStageToDrawn(mapCircadianSleepStage(st.stage)),
                    )
                }
            }
            val rawHr = if (fixtureRecord != null) {
                fixtureRecord.hrPoints.filter { (ts, _) -> ts in activeWinStart until window.endEpochSec }
            } else {
                matchedSnapshot?.dayProfile?.hrSamples.orEmpty()
                    .mapNotNull { s -> s.value?.takeIf { s.ts in activeWinStart until window.endEpochSec }?.let { s.ts to it } }
            }
            val sampleRows = fixtureRecord?.rrPointsMs.orEmpty()
                .filter { (ts, _) -> ts in activeWinStart until (activeWinStart + 3_600L) }

            // Real prior-night Carbon Paper: most recent prior night with >= 16 measured R-R rows aligned from onset.
            val compare = if (preview != null && sampleRows.size >= 8) {
                preview.prior?.let { preview.comparison(activeWinStart, dates.dayMonth(it.date)) }
            } else if (!isSample && rrRead != null && !rrRead.truncated && rrRead.rows.size >= 8 &&
                night != null && night.startTs < window.endEpochSec && night.endTs > activeWinStart) {
                val priorNights = runCatchingCancellable {
                    val earliest = Instant.ofEpochSecond(activeWinStart).atZone(zone).minusDays(14).toEpochSecond()
                    GooseStoreGateway.readNights(context, earliest, night.startTs)
                }.getOrNull().orEmpty()
                    .filter { it.endTs < night.startTs }
                    .sortedByDescending { it.startTs }
                val offsetFromOnset = (activeWinStart - night.startTs).coerceAtLeast(0L)
                var found: MicroNightTrace? = null
                for (cand in priorNights.take(7)) {
                    val cStart = cand.startTs + offsetFromOnset
                    if (cStart >= cand.endTs) continue
                    val priorRead = runCatchingCancellable {
                        viewModel.loadRrTimedComplete(deviceId = activeStrapId, fromEpochSec = cStart, toEpochSec = cStart + 3_600L)
                    }.getOrNull() ?: break
                    if (priorRead.truncated) break
                    if (priorRead.rows.size < 16) continue
                    val cEpochs = cand.stages.mapNotNull { st ->
                        val s0 = maxOf(st.start, cStart)
                        val s1 = minOf(st.end, cStart + 3_600L)
                        if (s1 <= s0) null else MicroSleepEpoch(
                            (s0 - cStart).toDouble(),
                            (s1 - s0).toDouble(),
                            circadianStageToDrawn(mapCircadianSleepStage(st.stage)),
                        )
                    }
                    val dayLbl = dates.dayMonth(Instant.ofEpochSecond(cand.endTs).atZone(zone).toLocalDate())
                    found = GooseSpacetimeMicroEngine.buildFromRaw(
                        title = dayLbl,
                        subtitle = "Carbon: $dayLbl",
                        windowStartSec = activeWinStart,
                        rawRr = priorRead.rows.filter { it.ts in cStart until (cStart + 3_600L) }.map { (it.ts.toDouble() - cStart.toDouble() + activeWinStart.toDouble()) to it.rrMs.toDouble() },
                        epochs = cEpochs,
                        isDemo = false,
                    )
                    break
                }
                found
            } else null

            val read = when {
                rrRead != null -> rrRead.toReadModel()
                isSample -> RrPaginatedRead(
                    rows = sampleRows,
                    fromEpochSec = activeWinStart,
                    toEpochSec = activeWinStart + 3_600L,
                    truncated = false,
                )
                else -> RrPaginatedRead(
                    rows = emptyList(),
                    fromEpochSec = activeWinStart,
                    toEpochSec = activeWinStart + 3_600L,
                    truncated = activeStrapId.isNotBlank(),
                )
            }
            LoadedRrHour(
                read = read.copy(rows = if (read.truncated) emptyList() else read.rows.filter {
                    it.first in activeWinStart until window.endEpochSec
                }),
                rawHr = rawHr,
                epochs = epochs,
                compare = compare,
            )
        }
    }

    val intervalsModel = remember(loaded, selectedDate, isSample, filledSample, dates, zone) {
        loaded?.let { l ->
            val src = if (isSample || filledSample != null) "Sample data (${dates.dayMonth(selectedDate)})" else "Measured R-R"
            val result = buildRrIntervalsModel(
                result = l.read,
                title = formatSpacetimeClockHm(activeWinStart, zone),
                sourceLabel = src,
                rawHr = l.rawHr,
                epochs = l.epochs,
            )
            if (isSample || filledSample != null) result.copy(trace = result.trace.copy(isDemo = true)) else result
        }
    }

    val prior = loaded?.compare?.takeIf { it.beats.isNotEmpty() && !intervalsModel?.trace?.beats.isNullOrEmpty() }
    val activeCompare = prior?.takeIf { compareEnabled }
    val facts = remember(intervalsModel, activeCompare) {
        intervalsModel?.let { computeRrAutonomicFacts(it.trace, activeCompare) }
    }
    val provenanceLine = remember(intervalsModel, facts) {
        if (intervalsModel != null && facts != null) {
            when {
                intervalsModel.provenance.truncated -> "R-R read incomplete"
                facts.rawBeatCount == 0 -> "No beats in this hour"
                else -> rrProvenanceLine(intervalsModel.provenance, facts.rawBeatCount, facts.gapCount)
            }
        } else {
            ""
        }
    }
    val truncationNotice = remember(intervalsModel, facts) {
        if (intervalsModel != null && facts != null) {
            val lastClock = intervalsModel.trace.beats.lastOrNull()?.let {
                formatSpacetimeClockHm(intervalsModel.trace.windowStartSec + it.offsetSec.toLong(), zone)
            }
            rrTruncationNotice(intervalsModel.provenance, facts.rawBeatCount, lastClock)
        } else {
            null
        }
    }

    val (rrPlot, stagePlot) = remember(intervalsModel, activeCompare) {
        if (intervalsModel == null) {
            null to null
        } else {
            val trace = intervalsModel.trace
            val startMs = trace.windowStartEpochSecMs()
            val endMs = trace.windowEndEpochSecMs()
            val domain = startMs..endMs
            val primarySegs = RrTrace.segments(trace.beats, trace.windowDurationSec)
            val compareSegs = activeCompare?.let { RrTrace.segments(it.beats, it.windowDurationSec) }.orEmpty()
            val yDomain = rrYDomain(primarySegs + compareSegs)
            val gapsMs = RrTrace.unmeasuredRanges(trace).map { gap ->
                (startMs + (gap.startOffsetSec * 1000.0).roundToLong())..(startMs + (gap.endOffsetSec * 1000.0).roundToLong())
            }

            fun segSamples(segs: List<com.noop.analytics.spacetime.RrTraceSegment>): List<PlotSpec.Sample> = buildList {
                segs.forEachIndexed { idx, seg ->
                    if (idx > 0) {
                        val ms = startMs + ((seg.xFractions.firstOrNull()?.toDouble() ?: 0.0) * trace.windowDurationSec * 1000.0).roundToLong()
                        add(PlotSpec.Sample(ms - 1L, null))
                    }
                    for (i in 0 until seg.pointCount) {
                        val ms = startMs + (seg.xFractions[i].toDouble() * trace.windowDurationSec * 1000.0).roundToLong()
                        add(PlotSpec.Sample(ms, seg.meanMs[i].toDouble()))
                    }
                }
            }

            val rrLanes = buildList {
                add(PlotSpec.Lane("primary_rr", Signal.Recovery, segSamples(primarySegs), endpoint = true))
                if (activeCompare != null && compareSegs.isNotEmpty()) {
                    add(PlotSpec.Lane("carbon_rr", Signal.Neutral, segSamples(compareSegs), dashed = true))
                }
            }

            val numBeats = String.format(java.util.Locale.US, "%,d", trace.beats.size)
            val runWord = if (primarySegs.size == 1) "run" else "runs"
            val rSpec = PlotSpec(
                mode = PlotSpec.Mode.Line,
                domain = domain,
                lanes = rrLanes,
                gaps = gapsMs,
                spoken = "R-R beat intervals over one hour, $numBeats beats in ${primarySegs.size} $runWord",
                id = "rr_oscilloscope",
                values = yDomain.start.toDouble()..yDomain.endInclusive.toDouble(),
                height = 248.dp,
                axisFormat = PlotSpec.AxisFormat.MinutesSeconds,
            )

            val stSamples = buildList {
                trace.epochs.forEach { ep ->
                    val y = stageLaneValue(ep.stage)
                    val sMs = startMs + (ep.offsetSec * 1000.0).roundToLong()
                    val eMs = startMs + ((ep.offsetSec + ep.durationSec) * 1000.0).roundToLong()
                    if (y != null && eMs > sMs) {
                        add(PlotSpec.Sample(sMs, y))
                        add(PlotSpec.Sample(eMs, y))
                    } else if (eMs > sMs) {
                        add(PlotSpec.Sample(sMs, null))
                    }
                }
            }
            val sSpec = PlotSpec(
                mode = PlotSpec.Mode.Stage,
                domain = domain,
                lanes = listOf(PlotSpec.Lane("rr_stages", Signal.Sleep, stSamples)),
                spoken = "Sleep stages across the hour",
                id = "rr_stages",
                values = 0.0..3.5,
                height = GooseSpacing.coreRuler,
                axisLabels = false,
                axisFormat = PlotSpec.AxisFormat.MinutesSeconds,
            )
            rSpec to sSpec
        }
    }

    fun startPlayback(scrubSec: Double) {
        val trace = intervalsModel?.trace ?: return
        val last = trace.beats.lastOrNull() ?: return
        val startOffsetSec = scrubSec.takeIf { it in 0.0..last.offsetSec } ?: 0.0
        stopAudio()
        isPlaying = true
        playbackJob = scope.launch {
            try {
                runUnifiedRrPlayback(
                    primaryBeats = trace.beats,
                    compareBeats = prior?.beats,
                    startOffsetSec = startOffsetSec,
                    isCompareEnabled = { compareEnabled },
                    isPlaying = { isPlaying },
                    onPrimaryGap = { skippingGapSec = it },
                ) { isPrimary, offsetSec ->
                    if (isPrimary) {
                        playbackOffsetSec = offsetSec
                        pulseJob?.cancel()
                        pulseActive = true
                        pulseJob = scope.launch {
                            delay(RrPlayback.PULSE_LIT_MS)
                            pulseActive = false
                        }
                    }
                    val out = currentOutput
                    val vibrate = out.hapticsEnabled && NoopPrefs.vibrationEnabled(context)
                    if (vibrate) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                    GoosePiezoSynth.playPhaseBeat(
                        context = context,
                        isPrimary = isPrimary,
                        soundEnabled = out.soundEnabled && NoopPrefs.gooseTwinSoundEnabled(context),
                        hapticsEnabled = vibrate,
                    )
                }
            } finally {
                playbackOffsetSec = null
                skippingGapSec = null
                pulseJob?.cancel()
                isPlaying = false
                pulseActive = false
                GoosePiezoSynth.stopAll()
            }
        }
    }

    val uiModel = RrOscilloscopeUiModel(
        isLoading = loaded == null || intervalsModel == null,
        selectedDate = selectedDate,
        hourOffset = hourOffset,
        windowStartEpochSec = activeWinStart,
        windowClockLabel = window.clockLabel,
        zone = zone,
        playbackOffsetSec = playbackOffsetSec,
        skippingGapSec = skippingGapSec,
        intervalsModel = intervalsModel,
        compareTrace = prior,
        compareEnabled = activeCompare != null,
        facts = facts,
        provenanceLine = provenanceLine,
        truncationNotice = truncationNotice,
        rrPlot = rrPlot,
        stagePlot = stagePlot,
        isPlaying = isPlaying,
        pulseActive = pulseActive,
        playbackOutput = playbackOutput,
        canStepForward = canStepForward,
    )

    val onEvent: (RrOscilloscopeEvent) -> Unit = onEvent@{ event ->
        when (event) {
            RrOscilloscopeEvent.Back -> {
                stopAudio()
                onClose()
            }
            RrOscilloscopeEvent.OpenSleepNight -> {
                stopAudio()
                onOpenSleepNight()
            }
            RrOscilloscopeEvent.StopPlayback -> stopAudio()
            is RrOscilloscopeEvent.StepHour -> {
                val candidateOffset = hourOffset + event.delta
                val candidateWinStart = activeWinStart + event.delta * 3_600L
                val currentNowSec = GooseSessionClocks.current().nowSec()
                if (event.delta > 0 && candidateWinStart >= currentNowSec) {
                    return@onEvent
                }
                stopAudio()
                compareEnabled = false
                hourOffset = candidateOffset
                onHourOffsetChanged(candidateOffset)
            }
            RrOscilloscopeEvent.ToggleCompare -> {
                if (uiModel.canCompare) {
                    compareEnabled = !compareEnabled
                }
            }
            RrOscilloscopeEvent.CyclePlaybackOutput -> {
                val next = playbackOutput.next()
                playbackOutput = next
                GoosePlaybackOutputStore.save(context, next, isSample)
            }
            RrOscilloscopeEvent.TogglePlayPause -> {
                if (isPlaying) stopAudio() else if (uiModel.unavailable == null) startPlayback(scrubOffsetSec ?: 0.0)
            }
            is RrOscilloscopeEvent.SetScrubOffset -> {
                scrubOffsetSec = event.offsetSec
            }
        }
    }

    return uiModel to onEvent
}

private fun MicroNightTrace.windowStartEpochSecMs(): Long = windowStartSec * 1000L
private fun MicroNightTrace.windowEndEpochSecMs(): Long =
    windowStartSec * 1000L + (windowDurationSec * 1000.0).roundToLong()
