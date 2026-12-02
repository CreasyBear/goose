package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Restaurant
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkSnapshotLoader
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.data.WorkoutRow
import com.noop.prefs.dismissedTrainingWorkouts
import com.noop.ui.AppViewModel
import com.noop.ui.readMergedJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

// =============================================================================
// 4. FULL-DAY TIMELINE SCREEN — NATIVE LAYER B OSCILLOSCOPE + DAY EVENTS RAIL
// =============================================================================

internal data class IntradayCardiacSummary(
    val sleepHrBpm: Int?,
    val dayHrBpm: Int?,
    val peakBpm: Int?,
    val rhrBpm: Int?,
    val isSplitBySleep: Boolean = false,
) {
    val secondaryHrLabel: String
        get() = if (isSplitBySleep) "DAY HR" else "AVG HR"
}

internal fun computeIntradayCardiacSummary(
    hrPoints: List<CoreRead.HeartPoint>,
    night: CoreRead.Night?,
    restingHr: Int?,
): IntradayCardiacSummary {
    val valid = hrPoints.filter { it.bpm.isFinite() && it.bpm > 0.0 }
    val hasNightWindow = night != null && night.endTs > night.startTs
    val sleepSamples = if (hasNightWindow) {
        valid.filter { it.ts in night!!.startTs..night.endTs }
    } else {
        emptyList()
    }
    val daySamples = if (hasNightWindow) {
        valid.filter { it.ts !in night!!.startTs..night.endTs }
    } else {
        valid
    }
    return IntradayCardiacSummary(
        sleepHrBpm = sleepSamples.takeIf { it.isNotEmpty() }?.map { it.bpm }?.average()?.roundToInt(),
        dayHrBpm = daySamples.takeIf { it.isNotEmpty() }?.map { it.bpm }?.average()?.roundToInt(),
        peakBpm = valid.maxOfOrNull { it.bpm }?.roundToInt(),
        rhrBpm = restingHr ?: night?.restingHr,
        isSplitBySleep = hasNightWindow,
    )
}

private data class DayTimelineSnapshot(
    val hrSamples: List<TimedDatum>,
    val hrGrainTag: String,
    val restingHr: Int?,
    val stressDay: com.noop.core.CoreStress.Day?,
    val mainNight: CoreRead.Night?,
    val naps: List<CoreRead.Nap>,
    val meals: List<CoreFood.Meal> = emptyList(),
    val burnPoints: List<CoreEnergyDetail.Point> = emptyList(),
    val journalCount: Int,
    val provenance: GooseDayProvenance?,
    val pk24hSnap: Pk24hSnapshot? = null,
)

private sealed interface DayTimelineEventItem {
    val sortEpochSec: Long

    data class Workout(val workout: WorkoutRow) : DayTimelineEventItem {
        override val sortEpochSec: Long get() = workout.startTs
    }

    data class Dose(val dose: GoosePkActivityRowModel) : DayTimelineEventItem {
        override val sortEpochSec: Long get() = dose.takenAtEpochSec
    }

    data class Meal(val meal: CoreFood.Meal) : DayTimelineEventItem {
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
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    var snapshot by remember(selectedDate) { mutableStateOf<DayTimelineSnapshot?>(null) }
    var pinnedWindowId by remember(selectedDate) { mutableStateOf<String?>(null) }

    val zone = remember { ZoneId.systemDefault() }
    val (dayStart, dayEnd) = remember(selectedDate, zone) {
        GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
    }

    val dayWorkouts = remember(workouts, selectedDate, zone) {
        workouts.filter {
            Instant.ofEpochSecond(it.startTs).atZone(zone).toLocalDate() == selectedDate
        }.sortedBy { it.startTs }
    }

    LaunchedEffect(selectedDate, coreRevision) {
        snapshot = withContext(Dispatchers.IO) {
            CoreRead.open(context)
            val nightFrom = selectedDate.minusDays(1).atTime(15, 0).atZone(zone).toEpochSecond()
            val mainNight = CoreRead.nights(nightFrom, dayEnd).maxByOrNull { it.endTs - it.startTs }
            val naps = CoreRead.naps(dayStart, dayEnd)
            val dayKey = selectedDate.toString()
            val day = CoreRead.day(dayKey)
            val fineBuckets = runCatchingCancellable {
                viewModel.repo.hrBucketsUnion(viewModel.activeStrapId, dayStart, dayEnd, 60L)
            }.getOrNull().orEmpty()
            val (hrData, grainTag) = if (fineBuckets.isNotEmpty()) {
                fineBuckets.map { TimedDatum(it.bucket, it.avgBpm) } to "60S HR"
            } else {
                CoreRead.heartRate(dayStart, dayEnd).map { TimedDatum(it.ts, it.bpm) } to "5 MIN MEAN"
            }
            val stressDay = if (com.noop.core.CoreReaderState.coreAvailable) {
                runCatchingCancellable {
                    com.noop.core.CoreStress.day(dayKey, personalBaseline = com.noop.prefs.NoopPrefs.stressPersonalBaseline(context))
                }.getOrNull()
            } else null
            val journal = runCatchingCancellable {
                readMergedJournal(viewModel.repo, viewModel.activeStrapId, dayKey, dayKey)
            }.getOrDefault(emptyList())
            val pk24h = runCatchingCancellable {
                PkSnapshotLoader.create(context).load24hSnapshot(selectedDate, zone)
            }.getOrNull()
            val meals = runCatchingCancellable {
                CoreFood.day(dayKey)?.meals.orEmpty()
            }.getOrDefault(emptyList())
            val burnPoints = runCatchingCancellable {
                CoreEnergyDetail.read(context, dayKey, "seven_day", dismissedTrainingWorkouts(context))?.points.orEmpty()
            }.getOrDefault(emptyList())
            DayTimelineSnapshot(
                hrSamples = hrData,
                hrGrainTag = grainTag,
                restingHr = day?.restingHr,
                stressDay = stressDay,
                mainNight = mainNight,
                naps = naps,
                meals = meals,
                burnPoints = burnPoints,
                journalCount = journal.size,
                provenance = viewModel.resolveDayProvenance(dayKey, day?.heroSource.orEmpty()),
                pk24hSnap = pk24h,
            )
        }
    }

    val timelineDatasetKey = remember(selectedDate, zone.id, coreRevision, snapshot?.hrSamples?.size) {
        DatasetKey(
            sourceIdentity = viewModel.activeStrapId.ifBlank { "core" },
            metricKey = "day_timeline",
            windowKey = selectedDate.toString(),
            zoneId = zone.id,
            revision = coreRevision,
        )
    }
    val preparedUnified = remember(timelineDatasetKey, snapshot, dayWorkouts, zone) {
        val snap = snapshot ?: return@remember null
        val stressPts = snap.stressDay?.result?.let { r ->
            if (r.timeline.isNotEmpty()) r.timeline else r.hours
        }.orEmpty()
        val sWin = snap.stressDay?.let { sd ->
            if (sd.windowStartTs != null && sd.windowEndTs != null && sd.windowEndTs > sd.windowStartTs) {
                EpochWindow(sd.windowStartTs, sd.windowEndTs)
            } else null
        }
        val dayChart = GooseDayChartMath.prepareDayChart(
            date = selectedDate,
            zone = zone,
            hrSamples = snap.hrSamples,
            hrGrainTag = snap.hrGrainTag,
            stressPoints = stressPts,
            stressDensityMode = snap.stressDay?.densityMode ?: "hourly",
            stressWindow = sWin,
            dayMeanStress = snap.stressDay?.result?.dayMean,
            mainNight = snap.mainNight,
            naps = snap.naps,
            workouts = dayWorkouts,
        )
        GooseUnifiedDayProfileMath.prepare(
            dayChart = dayChart,
            pkSnapshot = snap.pk24hSnap,
            meals = snap.meals,
            burnPoints = snap.burnPoints,
            mainNight = snap.mainNight,
            zone = zone,
        )
    }

    val cardiacSummary = remember(snapshot) {
        val snap = snapshot ?: return@remember null
        val pts = snap.hrSamples.mapNotNull { it.value?.let { v -> CoreRead.HeartPoint(it.ts, v) } }
        computeIntradayCardiacSummary(pts, snap.mainNight, snap.restingHr)
    }
    val portraitScrollState = rememberScrollState()
    val epochDay = selectedDate.toEpochDay()

    if (fullScreenLandscape) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(tokens.surfaceInstrument)
                .consumeLandscapeBackdropPointers()
                .displayCutoutPadding()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            val unified = preparedUnified
            val prep = unified?.dayChart
            if (unified == null || prep == null) {
                Text("—", style = GooseType.MonoHero)
            } else if (
                prep.hrSeries.validSamples.isEmpty() &&
                prep.stressIntervals?.intervals.isNullOrEmpty() &&
                !unified.hasLowerRail
            ) {
                Text(
                    text = "NO HEART RATE TRACE FOR $selectedDate",
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                )
            } else {
                val avgBpm = prep.hrStats?.avg?.roundToInt()
                GooseUnifiedDayProfileChart(
                    prepared = unified,
                    datasetKey = timelineDatasetKey,
                    title = "24h Physiology & Intake",
                    kicker = "UNIFIED DAY PROFILE",
                    restValue = avgBpm?.let { "$it bpm" } ?: "—",
                    restTag = "24H MEAN",
                    restLegend = prep.hrGrainTag,
                    initialLens = UnifiedDayLens.STRESS,
                    externalPinnedWindowId = pinnedWindowId,
                    onOpenBodyLoadPk = { onOpenBodyLoadPk(selectedDate.toEpochDay()) },
                    onOpenSleep = onOpenSleep,
                    onOpenWorkoutId = { wid ->
                        dayWorkouts.firstOrNull { "workout:${it.deviceId}:${it.startTs}:${it.sport}" == wid }
                            ?.let(onOpenWorkout)
                    },
                    fullScreenLandscape = true,
                    landscapeDateLabel = selectedDate.toString(),
                    sessionHolder = sessionHolder,
                    sessionEpochDay = epochDay,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        if (showHeader) {
            GooseSubpageHeader(
                title = "Full-Day Timeline",
                subtitle = "$selectedDate · 24H TRACE",
                onBack = onBack,
                instrumentMode = true,
            )
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(portraitScrollState),
            ) {
                GooseInstrumentPanel(
                    title = "24H UNIFIED PROFILE",
                    trailing = snapshot?.hrGrainTag ?: "24H",
                    trailingColor = tokens.contentTertiary,
                ) {
                    val unified = preparedUnified
                    val prep = unified?.dayChart
                    if (unified == null || prep == null) {
                        Text("—", style = GooseType.MonoHero, modifier = Modifier.padding(vertical = 20.dp))
                    } else if (
                        prep.hrSeries.validSamples.isEmpty() &&
                        prep.stressIntervals?.intervals.isNullOrEmpty() &&
                        !unified.hasLowerRail
                    ) {
                        Text(
                            text = "NO HEART RATE TRACE FOR $selectedDate",
                            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                            modifier = Modifier.padding(vertical = 16.dp),
                        )
                    } else {
                        val avgBpm = prep.hrStats?.avg?.roundToInt()
                        GooseUnifiedDayProfileChart(
                            prepared = unified,
                            datasetKey = timelineDatasetKey,
                            title = "24h Physiology & Intake",
                            kicker = "UNIFIED DAY PROFILE",
                            restValue = avgBpm?.let { "$it bpm" } ?: "—",
                            restTag = "24H MEAN",
                            restLegend = prep.hrGrainTag,
                            initialLens = UnifiedDayLens.STRESS,
                            externalPinnedWindowId = pinnedWindowId,
                            onOpenBodyLoadPk = { onOpenBodyLoadPk(selectedDate.toEpochDay()) },
                            onOpenSleep = onOpenSleep,
                            onOpenWorkoutId = { wid ->
                                dayWorkouts.firstOrNull { "workout:${it.deviceId}:${it.startTs}:${it.sport}" == wid }
                                    ?.let(onOpenWorkout)
                            },
                            sessionHolder = sessionHolder,
                            sessionEpochDay = epochDay,
                        )
                        if (cardiacSummary != null) {
                            Spacer(Modifier.height(10.dp))
                            GooseHairlineDivider()
                            Spacer(Modifier.height(8.dp))
                            DayTimelineCardiacStrip(summary = cardiacSummary)
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                val pkRows = remember(snapshot?.pk24hSnap, zone) {
                    snapshot?.pk24hSnap?.let { buildPkActivityRowModelsFromSnapshot(it, zone = zone) }.orEmpty()
                }
                // Native date-scoped Day Events Rail (tapping a row pins its window on the chart or opens it)
                GooseDayTimeline(
                    selectedDate = selectedDate,
                    mainNight = snapshot?.mainNight,
                    naps = snapshot?.naps.orEmpty(),
                    workouts = dayWorkouts,
                    pkRows = pkRows,
                    meals = snapshot?.meals.orEmpty(),
                    eveningSleepOnsetEpochSec = snapshot?.pk24hSnap?.nocturnalNadir?.sleepStartEpochSec,
                    journalCount = snapshot?.journalCount ?: 0,
                    onOpenSleep = {
                        val id = snapshot?.mainNight?.let { "sleep:${it.startTs}" }
                        if (id != null && pinnedWindowId != id) {
                            pinnedWindowId = id
                        } else {
                            onOpenSleep()
                        }
                    },
                    onOpenWorkout = { w ->
                        val id = "workout:${w.deviceId}:${w.startTs}:${w.sport}"
                        if (pinnedWindowId != id) {
                            pinnedWindowId = id
                        } else {
                            onOpenWorkout(w)
                        }
                    },
                    onOpenDoseDetail = { doseId -> onOpenDoseDetail(doseId, selectedDate.toEpochDay()) },
                    onOpenJournal = onOpenJournal,
                )

                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    GooseProvenanceCaption(provenance = snapshot?.provenance)
                }
                Spacer(Modifier.height(32.dp))
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

private fun Modifier.consumeLandscapeBackdropPointers(): Modifier =
    pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                event.changes.forEach { change ->
                    if (!change.isConsumed) {
                        change.consume()
                    }
                }
            }
        }
    }

/**
 * Native Layer B Day Events Rail strictly bound to [selectedDate].
 */
@Composable
private fun GooseDayTimeline(
    selectedDate: LocalDate,
    mainNight: CoreRead.Night?,
    naps: List<CoreRead.Nap>,
    workouts: List<WorkoutRow>,
    pkRows: List<GoosePkActivityRowModel>,
    meals: List<CoreFood.Meal>,
    eveningSleepOnsetEpochSec: Long?,
    journalCount: Int,
    onOpenSleep: () -> Unit,
    onOpenWorkout: (WorkoutRow) -> Unit,
    onOpenDoseDetail: (String) -> Unit,
    onOpenJournal: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val totalEvents = (if (mainNight != null) 1 else 0) + naps.size + workouts.size + pkRows.size + meals.size + (if (journalCount > 0) 1 else 0)

    GooseInstrumentPanel(
        title = "DAY EVENTS · $selectedDate",
        trailing = "$totalEvents LOGGED",
    ) {
        if (totalEvents == 0) {
            Text(
                text = "No sleep, meals, workouts, doses, or journal entries recorded for $selectedDate",
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
        } else {
            var printed = 0
            if (mainNight != null) {
                val durMin = ((mainNight.endTs - mainNight.startTs).coerceAtLeast(0L)) / 60.0
                GooseHairlineRow(
                    icon = Icons.Rounded.Bedtime,
                    iconTint = tokens.signalSleep,
                    title = "Overnight Sleep",
                    subtitle = "${GooseLogic.formatEpochTime(mainNight.startTs)} – ${GooseLogic.formatEpochTime(mainNight.endTs)}",
                    trailingText = GooseLogic.formatDurationMinutes(durMin),
                    trailingColor = tokens.signalSleep,
                    onClick = onOpenSleep,
                )
                printed++
            }
            naps.forEach { nap ->
                if (printed > 0) GooseHairlineDivider()
                GooseHairlineRow(
                    icon = Icons.Rounded.Bedtime,
                    iconTint = tokens.contentSecondary,
                    title = "Nap",
                    subtitle = "${GooseLogic.formatEpochTime(nap.startTs)} – ${GooseLogic.formatEpochTime(nap.endTs)}",
                    trailingText = GooseLogic.formatDurationMinutes(nap.asleepMinutes),
                    trailingColor = tokens.contentSecondary,
                    onClick = onOpenSleep,
                )
                printed++
            }
            val chronological = remember(workouts, pkRows, meals) {
                buildList<DayTimelineEventItem>(workouts.size + pkRows.size + meals.size) {
                    workouts.forEach { add(DayTimelineEventItem.Workout(it)) }
                    pkRows.forEach { add(DayTimelineEventItem.Dose(it)) }
                    meals.forEach { add(DayTimelineEventItem.Meal(it)) }
                }.sortedBy { it.sortEpochSec }
            }
            chronological.forEach { item ->
                if (printed > 0) GooseHairlineDivider()
                when (item) {
                    is DayTimelineEventItem.Workout -> GooseActivityRow(
                        workout = item.workout,
                        onClick = { onOpenWorkout(item.workout) },
                    )
                    is DayTimelineEventItem.Dose -> GoosePkActivityRow(
                        model = item.dose,
                        compact = true,
                        onClick = { onOpenDoseDetail(item.dose.doseId) },
                    )
                    is DayTimelineEventItem.Meal -> {
                        val kcal = item.meal.totals["energy_kcal"] ?: item.meal.entries.sumOf { it.totals["energy_kcal"] ?: 0.0 }
                        val isLate = eveningSleepOnsetEpochSec != null &&
                            item.meal.start < eveningSleepOnsetEpochSec &&
                            (eveningSleepOnsetEpochSec - item.meal.start) < UNIFIED_PRE_BED_MEAL_WINDOW_SEC
                        val mealTitle = GooseUnifiedDayProfileMath.formatMealKindLabel(item.meal.kind)
                        val countLabel = if (item.meal.entries.size == 1) "1 item" else "${item.meal.entries.size} items"
                        GooseHairlineRow(
                            icon = Icons.Rounded.Restaurant,
                            iconTint = if (isLate) tokens.signalWarning else tokens.contentSecondary,
                            title = mealTitle,
                            subtitle = "${GooseLogic.formatEpochTime(item.meal.start)} · $countLabel" + if (isLate) " · Pre-bed <3h" else "",
                            trailingText = if (kcal > 0.0) "${kcal.roundToInt()} kcal" else "Logged",
                            trailingColor = if (isLate) tokens.signalWarning else tokens.contentPrimary,
                        )
                    }
                }
                printed++
            }
            if (journalCount > 0) {
                if (printed > 0) GooseHairlineDivider()
                GooseHairlineRow(
                    icon = Icons.Rounded.EditNote,
                    iconTint = tokens.contentSecondary,
                    title = "Daily Journal",
                    subtitle = "$journalCount entries logged",
                    trailingText = "$journalCount",
                    trailingColor = tokens.contentSecondary,
                    onClick = onOpenJournal,
                )
            }
        }
    }
}

@Composable
private fun DayTimelineCardiacStrip(summary: IntradayCardiacSummary) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        DayTimelineCardiacCell("SLEEP HR", summary.sleepHrBpm?.let { "$it" } ?: "—", tokens.signalSleep, Modifier.weight(1f))
        Box(modifier = Modifier.width(0.5.dp).height(30.dp).background(tokens.borderHairline))
        DayTimelineCardiacCell(summary.secondaryHrLabel, summary.dayHrBpm?.let { "$it" } ?: "—", tokens.contentPrimary, Modifier.weight(1f))
        Box(modifier = Modifier.width(0.5.dp).height(30.dp).background(tokens.borderHairline))
        DayTimelineCardiacCell("PEAK", summary.peakBpm?.let { "$it" } ?: "—", tokens.signalStrain, Modifier.weight(1f))
        Box(modifier = Modifier.width(0.5.dp).height(30.dp).background(tokens.borderHairline))
        DayTimelineCardiacCell("RHR", summary.rhrBpm?.let { "$it" } ?: "—", tokens.contentSecondary, Modifier.weight(1f))
    }
}

@Composable
private fun DayTimelineCardiacCell(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier.padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(label, style = GooseType.MonoLabel.copy(color = tokens.contentTertiary), maxLines = 1)
        Spacer(Modifier.height(2.dp))
        Text(value, style = GooseType.MonoValue.copy(color = valueColor), maxLines = 1)
    }
}
