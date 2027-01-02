package com.noop.ui.daytimeline

import com.noop.domain.GooseSessionClocks
import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.pk.PkCaffeineOnBoard
import com.noop.ui.today.TodayTimeStreamEngine
import com.noop.data.CoreFoodMeal
import com.noop.data.CoreHeartPoint
import com.noop.data.CoreNap
import com.noop.data.CoreNight
import com.noop.data.GooseStoreGateway

import com.noop.domain.DatasetKey
import com.noop.domain.EpochWindow
import com.noop.domain.GooseLogic

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackMutationSignal
import com.noop.core.CoreReaderState
import com.noop.data.WorkoutRow
import com.noop.ui.AppViewModel
import com.noop.ui.UnifiedDayProfileSessionHolder
import com.noop.ui.biohack.GoosePkActivityRowModel
import com.noop.ui.biohack.buildPkActivityRowModelsFromSnapshot
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.ScreenMode
import com.noop.ui.designsystem.SeriesTint
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.SpectralField
import com.noop.ui.designsystem.performGooseClockTick
import com.noop.ui.designsystem.rememberGooseDateFormats
import androidx.compose.foundation.lazy.rememberLazyListState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.strain.sessionMinutes
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import com.noop.ui.today.TodayTimeStreamProjection
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.formatSpacetimeClockHm
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import java.time.format.DateTimeFormatter
import java.util.Locale

private sealed interface DayTimelineEventItem {
    val sortEpochSec: Long
    data class Workout(val workout: WorkoutRow) : DayTimelineEventItem {
        override val sortEpochSec: Long get() = workout.startTs
    }
    data class Dose(val dose: GoosePkActivityRowModel) : DayTimelineEventItem {
        override val sortEpochSec: Long get() = dose.takenAtEpochSec
    }
    data class Meal(val meal: CoreFoodMeal) : DayTimelineEventItem {
        override val sortEpochSec: Long get() = meal.start
    }
}

@Composable
fun GooseDayTimelineScreen(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenSleep: () -> Unit,
    onOpenWorkout: (WorkoutRow) -> Unit = {},
    onOpenJournal: () -> Unit = {},
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit = { _, _ -> },
    onOpenBodyLoadPk: (epochDay: Long) -> Unit = {},
    showHeader: Boolean = true,
    fullScreenLandscape: Boolean = false,
    sessionHolder: UnifiedDayProfileSessionHolder? = null,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val foodRevision by GooseStoreGateway.foodWriteRevisionsFlow().collectAsStateWithLifecycle()
    val doseRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    var snapshot by remember(selectedDate, coreRevision, foodRevision, doseRevision) { mutableStateOf<DayTimelineSnapshot?>(null) }
    var pinnedWindowId by rememberSaveable(selectedDate) { mutableStateOf<String?>(null) }

    val zone = GooseSessionClocks.current().zone
    val dayWorkouts = remember(workouts, selectedDate, zone) {
        workouts.filter { com.noop.domain.logicalDay(Instant.ofEpochSecond(it.startTs).atZone(zone)) == selectedDate }.sortedBy { it.startTs }
    }
    LaunchedEffect(selectedDate, coreRevision, foodRevision, doseRevision) {
        snapshot = loadDayTimelineSnapshot(context, viewModel, selectedDate, zone)
    }

    val timelineDatasetKey = remember(selectedDate, zone.id, coreRevision, snapshot?.hrSamples?.size) {
        DatasetKey(viewModel.activeStrapId.ifBlank { "core" }, "day_timeline", selectedDate.toString(), zone.id, coreRevision)
    }
    val preparedUnified = remember(timelineDatasetKey, snapshot, dayWorkouts, zone, dates) {
        val snap = snapshot ?: return@remember null
        val stressPts = snap.stressDay?.result?.let { r -> if (r.timeline.isNotEmpty()) r.timeline else r.hours }.orEmpty()
        val sWin = snap.stressDay?.let { sd ->
            if (sd.windowStartTs != null && sd.windowEndTs != null && sd.windowEndTs > sd.windowStartTs) {
                EpochWindow(sd.windowStartTs, sd.windowEndTs)
            } else null
        }
        val dayChart = GooseDayChartMath.prepareDayChart(
            date = selectedDate, zone = zone, hrSamples = snap.hrSamples, hrGrainTag = snap.hrGrainTag,
            stressPoints = stressPts, stressDensityMode = snap.stressDay?.densityMode ?: "hourly",
            stressWindow = sWin, dayMeanStress = snap.stressDay?.result?.dayMean,
            mainNight = snap.mainNight, naps = snap.naps, workouts = dayWorkouts, dates = dates,
        )
        GooseUnifiedDayProfileMath.prepare(
            dayChart = dayChart, pkSnapshot = snap.pk24hSnap, meals = snap.meals,
            burnPoints = snap.burnPoints, mainNight = snap.mainNight, zone = zone, dates = dates, lowest = snap.lowest,
        )
    }

    val cardiacSummary = remember(snapshot) {
        val snap = snapshot ?: return@remember null
        val pts = snap.hrSamples.mapNotNull { it.value?.let { v -> CoreHeartPoint(it.ts, v) } }
        computeIntradayCardiacSummary(pts, snap.mainNight, snap.restingHr)
    }
    val epochDay = selectedDate.toEpochDay()
    val openDose: (String) -> Unit = { doseId -> onOpenDoseDetail(doseId, epochDay) }

    if (fullScreenLandscape) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(tokens.surfaceInstrument)
                .consumeLandscapeBackdropPointers()
                .displayCutoutPadding()
                .padding(horizontal = GooseSpacing.S8, vertical = GooseSpacing.S4),
            contentAlignment = Alignment.Center,
        ) {
            val unified = preparedUnified
            val prep = unified?.dayChart
            if (unified == null || prep == null) {
                CoreText("—", size = 24)
            } else if (prep.hrSeries.validSamples.isEmpty() && prep.stressIntervals?.intervals.isNullOrEmpty() && !unified.hasLowerRail) {
                CoreText("No heart rate trace for ${dates.weekdayDayMonth(selectedDate)}", size = 12, color = tokens.coreMeta)
            } else {
                val avgBpm = prep.hrStats?.avg?.roundToInt()
                DayClockProfile(
                    prepared = unified, datasetKey = timelineDatasetKey, title = "Day clock", kicker = "Day clock",
                    restValue = avgBpm?.let { "$it bpm" } ?: "—", restTag = "Average", restLegend = prep.hrGrainTag,
                    externalPinnedWindowId = pinnedWindowId, onOpenBodyLoadPk = { onOpenBodyLoadPk(epochDay) },
                    onOpenSleep = onOpenSleep,
                    onOpenWorkoutId = { wid ->
                        dayWorkouts.firstOrNull { "workout:${it.deviceId}:${it.startTs}:${it.sport}" == wid }?.let(onOpenWorkout)
                    },
                    fullScreenLandscape = true, landscapeDateLabel = dates.weekdayDayMonth(selectedDate),
                    sessionHolder = sessionHolder, sessionEpochDay = epochDay, onOpenDose = openDose,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        return
    }

    val pkRows = remember(snapshot?.pk24hSnap, zone) {
        snapshot?.pk24hSnap?.let { buildPkActivityRowModelsFromSnapshot(it, zone = zone) }.orEmpty()
    }
    val sourceFooter = remember(snapshot?.heroSource) {
        GooseSourceLabel.footerLabel(GooseSourceLabel.fromDaySource(snapshot?.heroSource))
    }
    val avgBpm = preparedUnified?.dayChart?.hrStats?.avg?.roundToInt()
    val view = LocalView.current
    val streamWindow = remember(selectedDate, zone) { BiologicalDayWindow.of(selectedDate, zone) }
    val streamNowSec = remember(selectedDate, coreRevision) { GooseSessionClocks.current().nowSec() }
    val fieldFocusState = remember(selectedDate) { mutableStateOf(FieldFocusState()) }
    var lastSnappedId by remember(selectedDate) { mutableStateOf<String?>(null) }
    LaunchedEffect(fieldFocusState.value.snappedMilestone?.id) {
        val id = fieldFocusState.value.snappedMilestone?.id
        if (id != null && id != lastSnappedId) view.performGooseClockTick()
        lastSnappedId = id
    }
    val dayStreamProjection by produceState<TodayTimeStreamProjection?>(
        initialValue = null,
        selectedDate,
        snapshot,
        zone,
        tokens,
        GooseCompoundColors.places,
    ) {
        val snap = snapshot ?: return@produceState
        val pkSnap = snap.pk24hSnap
        value = withContext(Dispatchers.Default) {
            val activeDoses = pkSnap?.todayDoses?.map { it.toPkDoseInput() }.orEmpty()
            val historyDoses = pkSnap?.doseInputsByCompoundId?.values?.flatten().orEmpty()
            val meals = pkSnap?.mealEpochsSec.orEmpty()
            val hrNorm = TodayTimeStreamEngine.buildMeasuredHrNormalized(snap.hrSamples, streamWindow)
            val nadirOffset = pkSnap?.nocturnalNadir?.rhrNadirOffsetHours
            val nadirStart = pkSnap?.nocturnalNadir?.sleepStartEpochSec
            val nadirEpoch = if (nadirStart != null && nadirOffset != null) {
                nadirStart + (nadirOffset * 3_600.0).toLong()
            } else {
                null
            }
            TodayTimeStreamEngine.computeProjection(
                window = streamWindow,
                zone = zone,
                caffeine = PkCaffeineOnBoard.specIn(pkSnap?.allCompounds.orEmpty()),
                nowEpochSec = streamNowSec,
                plannedBedtimeEpochSec = pkSnap?.plannedBedtimeEpochSec,
                activeDoses = activeDoses,
                historyDoses = historyDoses,
                mealEpochsSec = meals,
                measuredHr = hrNorm,
                mainNight = snap.mainNight,
                nadirEpochSec = nadirEpoch,
                nadirBpm = null,
                tokens = tokens,
            )
        }
    }
    val streamNowFraction = remember(streamNowSec, streamWindow) {
        streamWindow.fractionOrHidden(streamNowSec)
    }
    val streamBedFraction = remember(dayStreamProjection, streamWindow, zone) {
        val bedSec = dayStreamProjection?.bedtimeEpochSec
            ?: streamWindow.resolveBedtime(null, zone)
        streamWindow.fractionOrHidden(bedSec)
    }

    val projection = dayStreamProjection
    val bioTrackData = remember(selectedDate, zone, snapshot, cardiacSummary, projection, avgBpm, streamWindow, streamNowSec) {
        buildBiologicalDayTrackData(
            selectedDate = selectedDate,
            zone = zone,
            streamWindow = streamWindow,
            nowEpochSec = streamNowSec,
            snapshot = snapshot,
            avgBpm = avgBpm,
            cardiacSummary = cardiacSummary,
            projection = projection,
        )
    }

    val listState = rememberLazyListState()
    GooseScreen(
        mode = ScreenMode.Instrument,
        listState = listState,
    ) {
        if (showHeader) {
            item(key = "day_clock_bar", contentType = "top_bar") {
                GooseBar(
                    mode = BarMode.Top(back = Action("day_clock_back", "Back")),
                    title = Core14Type.Title("Day clock", dates.weekdayDayMonth(selectedDate), 22, maxLines = 1, softWrap = true),
                    leading = {},
                    trailing = {},
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                ) { ev ->
                    if (ev.command == Event.Command.Pop || ev.command == Event.Command.Dismiss) onBack()
                }
            }
        }
        item(key = "day_clock_hero", contentType = "hero") {
            GooseSurface(
                tier = Tier.Instrument,
                wash = Wash.Hero(Signal.Oxygen),
                cornerMark = false,
                modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                            CoreText("Day average heart rate", role = GooseType.Caption, color = tokens.contentSecondary)
                            GooseNumeral(
                                value = avgBpm?.toString() ?: "—",
                                unit = if (avgBpm != null) "bpm" else null,
                                type = Core14Type.Focal(40),
                                spoken = avgBpm?.let { "Average heart rate $it beats per minute" } ?: "Average heart rate unavailable",
                            )
                        }
                        sourceFooter?.takeIf { it.isNotBlank() }?.let { t ->
                            CoreText(t, role = GooseType.Caption, color = tokens.coreMeta)
                        }
                    }
                    GooseSurface(
                        tier = Tier.GraphCanvas,
                        wash = Wash.None,
                        cornerMark = false,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        val unified = preparedUnified
                        val prep = unified?.dayChart
                        if (unified != null && prep != null &&
                            (prep.hrSeries.validSamples.isNotEmpty() || !prep.stressIntervals?.intervals.isNullOrEmpty() || unified.hasLowerRail)
                        ) {
                            DayClockProfile(
                                prepared = unified, datasetKey = timelineDatasetKey, title = "Day clock", kicker = "Day clock",
                                restValue = avgBpm?.let { "$it bpm" } ?: "—", restTag = "Average", restLegend = prep.hrGrainTag,
                                externalPinnedWindowId = pinnedWindowId, onOpenBodyLoadPk = { onOpenBodyLoadPk(epochDay) },
                                onOpenSleep = onOpenSleep,
                                onOpenWorkoutId = { wid ->
                                    dayWorkouts.firstOrNull { "workout:${it.deviceId}:${it.startTs}:${it.sport}" == wid }?.let(onOpenWorkout)
                                },
                                sessionHolder = sessionHolder, sessionEpochDay = epochDay, onOpenDose = openDose,
                                modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S8),
                            )
                        } else {
                            Box(Modifier.fillMaxWidth().height(GooseSpacing.ChartSlabHeight), contentAlignment = Alignment.Center) {
                                CoreText("No heart rate trace recorded", size = 12, color = tokens.coreMeta)
                            }
                        }
                    }
                }
            }
        }
        if (bioTrackData != null) {
            item(key = "day_bio_tracks", contentType = "bio_tracks") {
                val startDateLabel = remember(selectedDate, dates) { dates.dayMonth(selectedDate) }
                val endDateLabel = remember(selectedDate, dates) { dates.dayMonth(selectedDate.plusDays(1)) }
                val cutoffLabel = remember(bioTrackData.measuredCutoffMs, zone) { formatSpacetimeClockHm(bioTrackData.measuredCutoffMs / 1_000L, zone) }
                val endClockLabel = remember(bioTrackData.gapEndMs, zone) { formatSpacetimeClockHm(bioTrackData.gapEndMs / 1_000L, zone) }
                val gapMinutes = remember(bioTrackData.measuredCutoffMs, bioTrackData.gapEndMs) {
                    ((bioTrackData.gapEndMs - bioTrackData.measuredCutoffMs).coerceAtLeast(0L) / 60_000L).toInt()
                }
                val hasGap = gapMinutes >= 15
                val gapRanges = remember(bioTrackData.measuredCutoffMs, bioTrackData.gapEndMs, hasGap) {
                    if (hasGap) listOf(bioTrackData.measuredCutoffMs..bioTrackData.gapEndMs) else emptyList()
                }
                val hrDomain = remember(bioTrackData.hrSamples) {
                    val vals = bioTrackData.hrSamples.mapNotNull { it.value?.takeIf(Double::isFinite) }
                    val lo = vals.minOrNull()?.let { kotlin.math.floor((it - 6.0) / 5.0) * 5.0 }?.coerceAtLeast(35.0) ?: 42.0
                    val hi = vals.maxOrNull()?.let { kotlin.math.ceil((it + 6.0) / 5.0) * 5.0 }?.coerceAtLeast(lo + 40.0) ?: 165.0
                    lo..hi
                }
                val cutoffFraction = remember(bioTrackData.bioStartMs, bioTrackData.bioEndMs, bioTrackData.measuredCutoffMs) {
                    val span = (bioTrackData.bioEndMs - bioTrackData.bioStartMs).coerceAtLeast(1L).toFloat()
                    ((bioTrackData.measuredCutoffMs - bioTrackData.bioStartMs).toFloat() / span).coerceIn(0f, 1f)
                }
                Box(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
                    DayClockBiologicalView(
                        data = bioTrackData,
                        endDateLabel = endDateLabel,
                        cutoffLabel = cutoffLabel,
                        endClockLabel = endClockLabel,
                        gapMinutes = gapMinutes,
                        hasGap = hasGap,
                        gapRanges = gapRanges,
                        hrDomain = hrDomain,
                        hrMid = ((hrDomain.start + hrDomain.endInclusive) * 0.5).roundToInt(),
                        cutoffFraction = cutoffFraction,
                        startDateLabel = startDateLabel,
                    )
                }
            }
        }
        if (projection != null) {
            item(key = "day_spectral_field", contentType = "spectral_field") {
                GooseSurface(
                    tier = Tier.Slab,
                    wash = Wash.Active(Signal.Caffeine),
                    cornerMark = false,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(GooseSpacing.S12),
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    ) {
                        CoreText("SPECTRAL EXPOSURE \u00B7 24H", role = GooseType.DiagnosticsMono, color = tokens.sigCaffeine)
                        GooseSurface(
                            tier = Tier.GraphCanvas,
                            wash = Wash.None,
                            cornerMark = false,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            SpectralField(
                                series = projection.series,
                                focus = fieldFocusState,
                                nowFraction = streamNowFraction,
                                bedtimeFraction = streamBedFraction,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(GooseSpacing.S8)
                                    .height(GooseSpacing.SpectralFieldHeight),
                                onFocusChange = { fieldFocusState.value = it },
                            )
                        }
                    }
                }
            }
        }
        if (cardiacSummary != null) {
            item(key = "cardiac_stats", contentType = "stats") {
                GooseSurface(
                    tier = Tier.Slab,
                    wash = Wash.None,
                    cornerMark = false,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                ) {
                    GooseRow(
                        model = RowSpec(
                            mode = RowSpec.Mode.StatColumns,
                            columns = listOf(
                                RowSpec.Stat("Sleep HR", cardiacSummary.sleepHrBpm?.let { "$it bpm" } ?: "—"),
                                RowSpec.Stat(cardiacSummary.secondaryHrLabel, cardiacSummary.dayHrBpm?.let { "$it bpm" } ?: "—"),
                                RowSpec.Stat("Peak", cardiacSummary.peakBpm?.let { "$it bpm" } ?: "—"),
                                RowSpec.Stat(GooseGlossary.RESTING_HR_SHORT, cardiacSummary.rhrBpm?.let { "$it bpm" } ?: "—"),
                            ),
                        ),
                        leading = {},
                        trailing = {},
                    ) {}
                }
            }
        }
        item(key = "day_events", contentType = "events") {
            GooseSurface(
                tier = Tier.Slab,
                wash = Wash.None,
                cornerMark = false,
                modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            ) {
                Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                    DayEventsList(
                        selectedDate = selectedDate, dates = dates, zone = zone,
                        mainNight = snapshot?.mainNight, naps = snapshot?.naps.orEmpty(), workouts = dayWorkouts,
                        pkRows = pkRows, meals = snapshot?.meals.orEmpty(),
                        eveningSleepOnsetEpochSec = snapshot?.pk24hSnap?.nocturnalNadir?.sleepStartEpochSec,
                        journalCount = snapshot?.journalCount ?: 0,
                        onOpenSleep = {
                            val id = snapshot?.mainNight?.let { "sleep:${it.startTs}" }
                            if (id != null && pinnedWindowId != id) pinnedWindowId = id else onOpenSleep()
                        },
                        onOpenWorkout = { w ->
                            val id = "workout:${w.deviceId}:${w.startTs}:${w.sport}"
                            if (pinnedWindowId != id) pinnedWindowId = id else onOpenWorkout(w)
                        },
                        onOpenDoseDetail = { doseId -> onOpenDoseDetail(doseId, epochDay) },
                        onOpenJournal = onOpenJournal,
                    )
                }
            }
        }
    }
}

private fun Modifier.consumeLandscapeBackdropPointers(): Modifier =
    pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                event.changes.forEach { change -> if (!change.isConsumed) change.consume() }
            }
        }
    }

@Composable
private fun DayEventsList(
    selectedDate: LocalDate,
    dates: GooseDateFormats,
    zone: ZoneId,
    mainNight: CoreNight?,
    naps: List<CoreNap>,
    workouts: List<WorkoutRow>,
    pkRows: List<GoosePkActivityRowModel>,
    meals: List<CoreFoodMeal>,
    eveningSleepOnsetEpochSec: Long?,
    journalCount: Int,
    onOpenSleep: () -> Unit,
    onOpenWorkout: (WorkoutRow) -> Unit,
    onOpenDoseDetail: (String) -> Unit,
    onOpenJournal: () -> Unit,
) {
    val colors = GooseTheme.colors
    val totalEvents = (if (mainNight != null) 1 else 0) + naps.size + workouts.size + pkRows.size + meals.size + (if (journalCount > 0) 1 else 0)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoreText("Day events", role = GooseType.TabularSmall, color = colors.contentSecondary)
            CoreText("$totalEvents logged", role = GooseType.Caption, color = colors.coreMeta)
        }
        Spacer(Modifier.height(GooseSpacing.S4))
        if (totalEvents == 0) {
            CoreText(
                "No sleep, meals, workouts, doses, or journal entries recorded for ${dates.weekdayDayMonth(selectedDate)}",
                size = 12,
                color = colors.coreMeta,
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            )
            return
        }
        if (mainNight != null) {
            GooseRow(
                model = RowSpec(
                    mode = RowSpec.Mode.Standard,
                    title = "Overnight sleep",
                    subtitle = "${dates.time(mainNight.startTs, zone)} – ${dates.time(mainNight.endTs, zone)}",
                    accessory = RowSpec.Accessory.Value(GooseLogic.formatDurationMinutes(overnightAsleepMinutes(mainNight))),
                    action = Action("day_event_sleep", "Overnight sleep"),
                    accent = SeriesTint(Signal.Sleep),
                ),
                leading = {},
                trailing = {},
            ) { onOpenSleep() }
        }
        naps.forEach { nap ->
            GooseRow(
                model = RowSpec(
                    mode = RowSpec.Mode.Standard,
                    title = "Nap",
                    subtitle = "${dates.time(nap.startTs, zone)} – ${dates.time(nap.endTs, zone)}",
                    accessory = RowSpec.Accessory.Value(GooseLogic.formatDurationMinutes(nap.asleepMinutes)),
                    action = Action("day_event_nap_${nap.startTs}", "Nap"),
                    accent = SeriesTint(Signal.Melatonin),
                ),
                leading = {},
                trailing = {},
            ) { onOpenSleep() }
        }
        val chronological = remember(workouts, pkRows, meals) {
            buildList<DayTimelineEventItem>(workouts.size + pkRows.size + meals.size) {
                workouts.forEach { add(DayTimelineEventItem.Workout(it)) }
                pkRows.forEach { add(DayTimelineEventItem.Dose(it)) }
                meals.forEach { add(DayTimelineEventItem.Meal(it)) }
            }.sortedBy { it.sortEpochSec }
        }
        chronological.forEach { item ->
            when (item) {
                is DayTimelineEventItem.Workout -> {
                    val w = item.workout
                    val manualNote = GooseSourceLabel.workoutManualNoHrNote(w.avgHr != null || w.maxHr != null, w.strain)
                    val sub = listOfNotNull("${dates.time(w.startTs, zone)} – ${dates.time(w.endTs, zone)}", manualNote).joinToString(" · ")
                    val valText = GooseLogic.formatSessionStrain(w) ?: GooseLogic.formatDurationMinutes(w.sessionMinutes())
                    GooseRow(
                        model = RowSpec(
                            mode = RowSpec.Mode.Standard,
                            title = w.sport,
                            subtitle = sub,
                            accessory = RowSpec.Accessory.Value(valText),
                            action = Action("day_event_workout_${w.startTs}", w.sport),
                            accent = SeriesTint(Signal.Strain),
                        ),
                        leading = {},
                        trailing = {},
                    ) { onOpenWorkout(w) }
                }
                is DayTimelineEventItem.Dose -> GooseRow(
                    model = RowSpec(
                        mode = RowSpec.Mode.Standard,
                        title = item.dose.title,
                        subtitle = dates.time(item.dose.takenAtEpochSec, zone),
                        accessory = RowSpec.Accessory.Value(item.dose.anchoredTrailingValue),
                        action = Action("day_event_dose_${item.dose.doseId}", item.dose.title),
                        accent = GooseCompoundColors.tint(item.dose.compoundId),
                    ),
                    leading = {
                        com.noop.ui.designsystem.GooseDot(
                            color = GooseCompoundColors.forCompound(item.dose.compoundId),
                            size = GooseSpacing.S8,
                        )
                    },
                    trailing = {},
                ) { onOpenDoseDetail(item.dose.doseId) }
                is DayTimelineEventItem.Meal -> {
                    val kcal = item.meal.totals["energy_kcal"] ?: item.meal.entries.sumOf { it.totals["energy_kcal"] ?: 0.0 }
                    val isLate = eveningSleepOnsetEpochSec != null &&
                        item.meal.start < eveningSleepOnsetEpochSec &&
                        (eveningSleepOnsetEpochSec - item.meal.start) < UNIFIED_PRE_BED_MEAL_WINDOW_SEC
                    val countLabel = if (item.meal.entries.size == 1) "1 item" else "${item.meal.entries.size} items"
                    GooseRow(
                        model = RowSpec(
                            mode = RowSpec.Mode.Standard,
                            title = GooseUnifiedDayProfileMath.formatMealKindLabel(item.meal.kind),
                            subtitle = "${dates.time(item.meal.start, zone)} · $countLabel" + if (isLate) " · Pre-bed <3h" else "",
                            accessory = RowSpec.Accessory.Value(if (kcal > 0.0) "${kcal.roundToInt()} kcal" else "Logged"),
                            accent = SeriesTint(if (isLate) Signal.Warning else Signal.Neutral),
                        ),
                        leading = {},
                        trailing = {},
                    ) {}
                }
            }
        }
        if (journalCount > 0) {
            GooseRow(
                model = RowSpec(
                    mode = RowSpec.Mode.Standard,
                    title = "Daily Journal",
                    subtitle = "$journalCount entries logged",
                    accessory = RowSpec.Accessory.Value("$journalCount"),
                    action = Action("day_event_journal", "Daily Journal"),
                ),
                leading = {},
                trailing = {},
            ) { onOpenJournal() }
        }
        Spacer(Modifier.height(GooseSpacing.S4))
    }
}

/**
 * Builds the `04:00–04:00` biological-day [BiologicalDayTrackData] from real Day Clock snapshot state,
 * stopping measured curves strictly at the last measured timestamp (or `nowEpochSec` on an open day)
 * so any off-wrist tail is hatched honestly instead of bridged.
 */
internal fun buildBiologicalDayTrackData(
    selectedDate: LocalDate,
    zone: ZoneId,
    streamWindow: BiologicalDayWindow,
    nowEpochSec: Long,
    snapshot: DayTimelineSnapshot?,
    avgBpm: Int?,
    cardiacSummary: IntradayCardiacSummary?,
    projection: TodayTimeStreamProjection?,
): BiologicalDayTrackData? {
    val snap = snapshot ?: return null
    val bioStartMs = streamWindow.startEpochSec * 1_000L
    val bioEndMs = streamWindow.endEpochSec * 1_000L
    val hrMeasured = snap.hrSamples.mapNotNull { pt ->
        val v = pt.value?.takeIf { it.isFinite() && it > 0.0 } ?: return@mapNotNull null
        if (pt.ts !in streamWindow.startEpochSec..streamWindow.endEpochSec) return@mapNotNull null
        pt.ts to v
    }
    if (hrMeasured.isEmpty() && snap.mainNight == null && snap.meals.isEmpty()) return null
    val latestHrSec = hrMeasured.maxOfOrNull { it.first }
    val cutoffSec = when {
        latestHrSec != null && latestHrSec < streamWindow.endEpochSec - 600L -> latestHrSec
        nowEpochSec in streamWindow.startEpochSec until streamWindow.endEpochSec -> nowEpochSec
        else -> streamWindow.endEpochSec
    }
    val measuredCutoffMs = cutoffSec * 1_000L
    val gapEndMs = minOf(nowEpochSec, streamWindow.endEpochSec) * 1_000L
    val hrSamples = buildList {
        var prev: Long? = null
        hrMeasured.filter { it.first <= cutoffSec }.sortedBy { it.first }.forEach { (ts, v) ->
            prev?.let { if (ts - it > 900L) add(PlotSpec.Sample((it + 1L) * 1_000L, null, source = "Strap")) }
            add(PlotSpec.Sample(ts * 1_000L, v, source = "Strap"))
            prev = ts
        }
    }
    val channels = projection?.series?.channels.orEmpty()
    val primaryCh = channels.firstOrNull { !it.compoundId.contains("caffeine", ignoreCase = true) } ?: channels.firstOrNull()
    val secondaryCh = channels.firstOrNull { it.compoundId != primaryCh?.compoundId && it.compoundId.contains("caffeine", ignoreCase = true) }
    val sampleEpochs = projection?.series?.sampleEpochsSec ?: LongArray(0)
    fun channelSamples(ch: com.noop.ui.designsystem.field.PkFieldChannel?): List<PlotSpec.Sample> {
        if (ch == null || sampleEpochs.isEmpty()) return emptyList()
        val maxSample = ch.samples.filter { it.isFinite() }.maxOrNull()?.takeIf { it > 0f } ?: return emptyList()
        return sampleEpochs.indices.mapNotNull { i ->
            val ep = sampleEpochs[i]
            if (ep < streamWindow.startEpochSec || ep > cutoffSec) return@mapNotNull null
            val v = ch.samples.getOrNull(i)?.takeIf { it.isFinite() } ?: return@mapNotNull null
            PlotSpec.Sample(ep * 1_000L, (v / maxSample).toDouble().coerceIn(0.0, 1.0), source = ch.label)
        }
    }
    val windowSpan = (streamWindow.endEpochSec - streamWindow.startEpochSec).coerceAtLeast(1L).toDouble()
    val sleepSegs = snap.mainNight?.stages.orEmpty().mapNotNull { st ->
        val s = ((st.start - streamWindow.startEpochSec).toDouble() / windowSpan).toFloat().coerceIn(0f, 1f)
        val e = ((st.end - streamWindow.startEpochSec).toDouble() / windowSpan).toFloat().coerceIn(s, 1f)
        if (e <= s) return@mapNotNull null
        val kind = when (st.stage.lowercase(Locale.US)) {
            "awake", "wake" -> DaySleepRibbonStage.Awake
            "rem" -> DaySleepRibbonStage.Rem
            "deep" -> DaySleepRibbonStage.Deep
            else -> DaySleepRibbonStage.Light
        }
        DaySleepRibbonSeg(s, e, kind)
    }
    val mealOffsets = snap.meals.mapNotNull { meal ->
        val off = (meal.start - streamWindow.startEpochSec).toDouble() / 3_600.0
        if (off in 0.0..24.0) off.toFloat() else null
    }.sorted()
    val mealTimes = snap.meals.map { formatSpacetimeClockHm(it.start, zone) }.sorted()
    val sleepMinText = snap.mainNight?.let { GooseLogic.formatDurationMinutes(overnightAsleepMinutes(it)) } ?: "\u2014"
    return BiologicalDayTrackData(
        selectedDate = selectedDate,
        zone = zone,
        bioStartMs = bioStartMs,
        bioEndMs = bioEndMs,
        measuredCutoffMs = measuredCutoffMs,
        gapEndMs = gapEndMs,
        hrSamples = hrSamples,
        averageHrBpm = avgBpm,
        sleepHrBpm = cardiacSummary?.sleepHrBpm,
        dayHrBpm = cardiacSummary?.dayHrBpm,
        peakHrBpm = cardiacSummary?.peakBpm,
        primaryCompoundLabel = primaryCh?.let { "${it.label.uppercase(Locale.US)} \u00B7 EXPOSURE" } ?: "EXPOSURE \u00B7 24H",
        primaryExposureSamples = channelSamples(primaryCh),
        primaryCompoundId = primaryCh?.compoundId,
        secondaryExposureLabel = secondaryCh?.let { "${it.label} ref overlay" },
        secondaryExposureSamples = channelSamples(secondaryCh),
        secondaryCompoundId = secondaryCh?.compoundId,
        sleepSegments = sleepSegs,
        sleepSummaryLabel = "Sleep: $sleepMinText",
        mealHourOffsets = mealOffsets,
        mealsSummaryLabel = if (mealTimes.isEmpty()) "Meals: none" else "Meals: ${mealTimes.take(4).joinToString(" \u00B7 ")}",
    )
}
