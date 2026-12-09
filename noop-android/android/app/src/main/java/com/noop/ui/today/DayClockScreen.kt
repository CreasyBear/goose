package com.noop.ui.today

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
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
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.data.WorkoutRow
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.SpectralField
import com.noop.ui.designsystem.performGooseClockTick
import com.noop.ui.designsystem.rememberGooseDateFormats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.EpochWindow
import com.noop.ui.GooseLogic
import com.noop.ui.biohack.GoosePkActivityRowModel
import com.noop.ui.UnifiedDayProfileSessionHolder
import com.noop.ui.biohack.buildPkActivityRowModelsFromSnapshot
import com.noop.ui.strain.sessionMinutes
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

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
    val dates = rememberGooseDateFormats()
    val foodRevision by CoreFood.writeRevisions.collectAsStateWithLifecycle()
    val doseRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    var snapshot by remember(selectedDate, coreRevision, foodRevision, doseRevision) { mutableStateOf<DayTimelineSnapshot?>(null) }
    var pinnedWindowId by rememberSaveable(selectedDate) { mutableStateOf<String?>(null) }

    val zone = remember { ZoneId.systemDefault() }
    val dayWorkouts = remember(workouts, selectedDate, zone) {
        workouts.filter { Instant.ofEpochSecond(it.startTs).atZone(zone).toLocalDate() == selectedDate }.sortedBy { it.startTs }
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
            burnPoints = snap.burnPoints, mainNight = snap.mainNight, zone = zone, dates = dates,
        )
    }

    val cardiacSummary = remember(snapshot) {
        val snap = snapshot ?: return@remember null
        val pts = snap.hrSamples.mapNotNull { it.value?.let { v -> CoreRead.HeartPoint(it.ts, v) } }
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
                Text("—", style = GooseType.Headline)
            } else if (prep.hrSeries.validSamples.isEmpty() && prep.stressIntervals?.intervals.isNullOrEmpty() && !unified.hasLowerRail) {
                Text("No heart rate trace for ${dates.weekdayDayMonth(selectedDate)}", style = GooseType.Caption.copy(color = tokens.contentTertiary))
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
    val streamWindowStartSec = remember(selectedDate, zone) {
        TodayTimeStreamEngine.dayStreamWindowStartEpochSec(selectedDate, zone)
    }
    val streamNowSec = remember(selectedDate, coreRevision) { Instant.now().epochSecond }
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
    ) {
        val snap = snapshot ?: return@produceState
        val pkSnap = snap.pk24hSnap
        value = withContext(Dispatchers.Default) {
            val activeDoses = pkSnap?.todayDoses?.map { it.toPkDoseInput() }.orEmpty()
            val historyDoses = pkSnap?.doseInputsByCompoundId?.values?.flatten().orEmpty()
            val meals = pkSnap?.mealEpochsSec.orEmpty()
            val hrNorm = TodayTimeStreamEngine.buildMeasuredHrNormalized(snap.hrSamples, streamWindowStartSec)
            val nadirOffset = pkSnap?.nocturnalNadir?.rhrNadirOffsetHours
            val nadirStart = pkSnap?.nocturnalNadir?.sleepStartEpochSec
            val nadirEpoch = if (nadirStart != null && nadirOffset != null) {
                nadirStart + (nadirOffset * 3_600.0).toLong()
            } else {
                null
            }
            TodayTimeStreamEngine.computeProjection(
                windowStartEpochSec = streamWindowStartSec,
                nowEpochSec = streamNowSec,
                plannedBedtimeEpochSec = pkSnap?.plannedBedtimeEpochSec,
                activeDoses = activeDoses,
                historyDoses = historyDoses,
                mealEpochsSec = meals,
                ghostConfig = WhatIfGhostConfig(enabled = false, ghostEpochSec = TodayTimeStreamEngine.defaultGhostDoseEpochSec(streamWindowStartSec)),
                measuredHr = hrNorm,
                mainNight = snap.mainNight,
                nadirEpochSec = nadirEpoch,
                nadirBpm = null,
                tokens = tokens,
            )
        }
    }
    val streamNowFraction = remember(streamNowSec, streamWindowStartSec) {
        TodayTimeStreamEngine.windowFractionOrHidden(streamNowSec, streamWindowStartSec)
    }
    val streamBedFraction = remember(dayStreamProjection, streamWindowStartSec) {
        val bedSec = dayStreamProjection?.bedtimeEpochSec
            ?: TodayTimeStreamEngine.resolveBedtimeEpochSec(streamWindowStartSec, null)
        TodayTimeStreamEngine.windowFractionOrHidden(bedSec, streamWindowStartSec)
    }

    GoosePageShell(
        title = "Day clock",
        subtitle = dates.weekdayDayMonth(selectedDate),
        onBack = onBack,
        showHeader = showHeader,
        major = {
            GooseMajorInstrument(
                kicker = "Day clock",
                value = avgBpm?.toString() ?: "—",
                unit = if (avgBpm != null) "bpm" else null,
                comparison = snapshot?.hrGrainTag,
                source = sourceFooter,
                plot = { plotModifier ->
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
                            modifier = plotModifier,
                        )
                    } else {
                        Box(plotModifier, contentAlignment = Alignment.Center) {
                            Text("No heart rate trace recorded", style = GooseType.Caption.copy(color = tokens.contentTertiary))
                        }
                    }
                },
            )
        },
    ) {
        val projection = dayStreamProjection
        if (projection != null) {
            item(key = "day_spectral_field", contentType = "spectral_field") {
                SpectralField(
                    series = projection.series,
                    focus = fieldFocusState,
                    nowFraction = streamNowFraction,
                    bedtimeFraction = streamBedFraction,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = GooseSpacing.PageEdge)
                        .height(GooseSpacing.SpectralFieldHeight),
                    onFocusChange = { fieldFocusState.value = it },
                )
            }
        }
        if (cardiacSummary != null) {
            item(key = "cardiac_stats", contentType = "stats") {
                GooseStatStrip(
                    cells = listOf(
                        GooseStatCell("Sleep HR", cardiacSummary.sleepHrBpm?.let { "$it bpm" } ?: "—"),
                        GooseStatCell(cardiacSummary.secondaryHrLabel, cardiacSummary.dayHrBpm?.let { "$it bpm" } ?: "—"),
                        GooseStatCell("Peak", cardiacSummary.peakBpm?.let { "$it bpm" } ?: "—"),
                        GooseStatCell(GooseGlossary.RESTING_HR_SHORT, cardiacSummary.rhrBpm?.let { "$it bpm" } ?: "—"),
                    ),
                )
            }
        }
        item(key = "day_events", contentType = "events") {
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
    GooseSection(title = "Day events", trailingDoor = "$totalEvents logged") {
        if (totalEvents == 0) {
            Text(
                "No sleep, meals, workouts, doses, or journal entries recorded for ${dates.weekdayDayMonth(selectedDate)}",
                style = GooseType.Caption.copy(color = tokens.contentTertiary),
            )
            return@GooseSection
        }
        var printed = 0
        if (mainNight != null) {
            GooseRecordRow(
                leadingDotColor = tokens.signalSleep,
                title = "Overnight sleep",
                subtitle = "${dates.time(mainNight.startTs, zone)} – ${dates.time(mainNight.endTs, zone)}",
                trailingText = GooseLogic.formatDurationMinutes(overnightAsleepMinutes(mainNight)),
                trailingColor = tokens.signalSleep,
                onClick = onOpenSleep,
            )
            printed++
        }
        naps.forEach { nap ->
            if (printed > 0) GooseHairlineDivider()
            GooseRecordRow(
                leadingDotColor = tokens.contentSecondary,
                title = "Nap",
                subtitle = "${dates.time(nap.startTs, zone)} – ${dates.time(nap.endTs, zone)}",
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
                is DayTimelineEventItem.Workout -> {
                    val w = item.workout
                    val manualNote = GooseSourceLabel.workoutManualNoHrNote(w.avgHr != null || w.maxHr != null, w.strain)
                    val sub = listOfNotNull("${dates.time(w.startTs, zone)} – ${dates.time(w.endTs, zone)}", manualNote).joinToString(" · ")
                    GooseRecordRow(
                        leadingDotColor = tokens.signalStrain,
                        title = w.sport,
                        subtitle = sub,
                        trailingText = w.strain?.let { GooseLogic.formatStrain(it) } ?: GooseLogic.formatDurationMinutes(w.sessionMinutes()),
                        onClick = { onOpenWorkout(w) },
                    )
                }
                is DayTimelineEventItem.Dose -> GooseRecordRow(
                    leadingDotColor = GooseCompoundColors.forCompound(item.dose.compoundId, tokens),
                    title = item.dose.title,
                    subtitle = dates.time(item.dose.takenAtEpochSec, zone),
                    trailingText = item.dose.anchoredTrailingValue,
                    onClick = { onOpenDoseDetail(item.dose.doseId) },
                )
                is DayTimelineEventItem.Meal -> {
                    val kcal = item.meal.totals["energy_kcal"] ?: item.meal.entries.sumOf { it.totals["energy_kcal"] ?: 0.0 }
                    val isLate = eveningSleepOnsetEpochSec != null &&
                        item.meal.start < eveningSleepOnsetEpochSec &&
                        (eveningSleepOnsetEpochSec - item.meal.start) < UNIFIED_PRE_BED_MEAL_WINDOW_SEC
                    val countLabel = if (item.meal.entries.size == 1) "1 item" else "${item.meal.entries.size} items"
                    GooseRecordRow(
                        leadingDotColor = if (isLate) tokens.signalWarning else tokens.contentSecondary,
                        title = GooseUnifiedDayProfileMath.formatMealKindLabel(item.meal.kind),
                        subtitle = "${dates.time(item.meal.start, zone)} · $countLabel" + if (isLate) " · Pre-bed <3h" else "",
                        trailingText = if (kcal > 0.0) "${kcal.roundToInt()} kcal" else "Logged",
                        trailingColor = if (isLate) tokens.signalWarning else tokens.contentPrimary,
                        showChevron = false,
                    )
                }
            }
            printed++
        }
        if (journalCount > 0) {
            if (printed > 0) GooseHairlineDivider()
            GooseRecordRow(
                title = "Daily Journal",
                subtitle = "$journalCount entries logged",
                trailingText = "$journalCount",
                trailingColor = tokens.contentSecondary,
                onClick = onOpenJournal,
            )
        }
        Spacer(Modifier.height(GooseSpacing.S8))
    }
}
