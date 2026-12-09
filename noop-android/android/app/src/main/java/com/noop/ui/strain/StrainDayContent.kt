package com.noop.ui.strain

import com.noop.data.NamedWeekRange
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.key
import kotlin.math.max
import kotlin.math.min
import androidx.compose.foundation.layout.size
import com.noop.ui.recovery.GooseRestModeControl
import com.noop.ui.designsystem.NamedWeekPanel
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.EpochWindow
import com.noop.ui.GooseLogic
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.LocalGooseLandscapeFullScreenActive
import com.noop.ui.designsystem.NamedWeek
import com.noop.ui.designsystem.NamedWeekArrows
import com.noop.ui.biohack.StrainPkActivitiesHost
import com.noop.ui.StrainTargetBand
import com.noop.ui.goose.TimedDatum
import com.noop.ui.designsystem.WeekEntryPage
import com.noop.ui.designsystem.namedWeekSubtitle
import com.noop.ui.designsystem.weekCount
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.noop.core.CoreTrainingReports
import com.noop.prefs.ProfileStore
import com.noop.data.WorkoutRow
import com.noop.prefs.UnitPrefs
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseMajorChartReadout
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.rememberGooseScrubState
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseMethodWorking
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.recovery.MethodWorkingDisclosure
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/** The day page, stateless: the Strain major over the day's cumulative curve, then its figures, target, sessions and doors. */
@Composable
internal fun StrainDayContent(
    selectedDate: LocalDate,
    section: StrainSection?,
    onSection: (StrainSection?) -> Unit,
    todayDate: LocalDate,
    week: NamedWeek?,
    range: NamedWeekRange,
    onSelectDate: (LocalDate) -> Unit,
    onOpenSubstancesWeek: () -> Unit,
    onRetry: () -> Unit,
    zone: ZoneId,
    activityConfirmation: @Composable () -> Unit,
    workouts: List<WorkoutRow>,
    coreRevision: Long,
    data: StrainDetailData?,
    onBack: () -> Unit,
    onStartActivity: () -> Unit,
    onAddPastActivity: () -> Unit,
    onOpenWorkout: (WorkoutRow) -> Unit,
    onOpenTimeline: () -> Unit,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: (epochDay: Long) -> Unit,
    onOpenProgression: (String?) -> Unit,
    onOpenMuscleProgression: (String) -> Unit,
    onDecideAmbiguousPair: (List<String>, Boolean) -> Unit,
    onOpenMetric: (GooseMetricKey) -> Unit = {},
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val fallbackMaxHr = remember { runCatching { ProfileStore.from(context.applicationContext).hrMax }.getOrDefault(190) }
    // The same model the workout pages resolve (HRR50 when resting HR is known), so one set of zones and labels.
    val zoneModel = remember(data?.dayEffort?.effort, fallbackMaxHr, data?.day?.restingHr) {
        GooseWorkoutHrMath.zoneModelFor(data?.dayEffort?.effort, fallbackMaxHr, data?.day?.restingHr?.toDouble())
    }
    val maxHr = remember(zoneModel) { zoneModel.maxHr.roundToInt() }
    val dayWindow = remember(selectedDate, zone) {
        EpochWindow(selectedDate.atStartOfDay(zone).toEpochSecond(), selectedDate.plusDays(1).atStartOfDay(zone).toEpochSecond())
    }
    val dayWorkouts = remember(workouts, selectedDate, zone) {
        workouts.filter { Instant.ofEpochSecond(it.startTs).atZone(zone).toLocalDate() == selectedDate }.sortedByDescending { it.startTs }
    }
    val zones = remember(data?.dayEffort?.effort?.zoneMinutes, data?.hrPoints, dayWindow, zoneModel, dayWorkouts) {
        strainDayZones(data?.dayEffort?.effort, dayWindow, zoneModel, dayWorkouts) { data?.hrPoints.orEmpty() }
    }
    val nowSec = remember(selectedDate, coreRevision) { minOf(dayWindow.endS, System.currentTimeMillis() / 1000L) }
    val dayScore = resolveDayEffort(data?.day?.effort, data?.dayEffort?.effort?.value)
    val dayStrain = remember(dayScore) { GooseLogic.effortToWhoopStrain(dayScore) }
    val training = remember(selectedDate, todayDate, data?.day?.charge, dayStrain, data?.trainingLoad, data?.strengthReport, data?.trainingSnapshot, nowSec, zone) {
        resolveStrainScreenTrainingContext(
            selectedDate = selectedDate, todayDate = todayDate, charge = data?.day?.charge, dayStrain0To21 = dayStrain,
            trainingLoad = data?.trainingLoad, strengthReport = data?.strengthReport, trainingSnapshot = data?.trainingSnapshot,
            nowEpochSec = nowSec, zone = zone,
        )
    }
    val prescription = training.prescription
    // The Recovery-tier band Today uses, except on an overreaching day, where the prescription's cap wins.
    val target = remember(data?.day?.charge, prescription) {
        if (prescription.tone == PrescriptionTone.CAUTION) StrainTargetBand(prescription.targetMin, prescription.targetMax, prescription.adjustment)
        else GooseLogic.strainTargetBand(data?.day?.charge)
    }
    val load = training.dualLaneModel
    val muscles = training.muscleSummary
    val sports = data?.sportBounceSummary ?: SportBounceBackSummary(null, 0, null, emptyList())
    val dayList = rememberLazyListState() // above the landscape return so the day keeps its place
    if (LocalGooseLandscapeFullScreenActive.current) return
    var history by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = section != null) { onSection(null) }
    val dates = rememberGooseDateFormats()
    val curve = remember(data?.hrPoints, dayWindow, dayWorkouts, data?.dayEffort?.effort?.restingHR, data?.day?.restingHr, maxHr, target, dayScore) {
        computeCumulativeStrainChronograph(
            hrPoints = data?.hrPoints.orEmpty().map { TimedDatum(it.ts, it.bpm) },
            dayWindow = dayWindow,
            workouts = dayWorkouts,
            restingHr = data?.dayEffort?.effort?.restingHR?.takeIf { it.isFinite() && it > 0.0 } ?: data?.day?.restingHr?.toDouble() ?: 60.0,
            maxHr = maxHr.toDouble(),
            target = target,
            authoritativeDayStrain0To21 = dayStrain,
        )
    }
    val series = remember(curve, selectedDate, zone, dates, coreRevision) {
        strainDaySeries(curve, DatasetKey("strain", "day_cumulative", selectedDate.toString(), zone.id, coreRevision), selectedDate, zone, dates, dayWorkouts)
    }
    val system = remember(context) { UnitPrefs.distanceSystem(context) }
    val nowEpoch = remember(dayWindow) { System.currentTimeMillis() / 1000 }
    val summary = remember(dayScore, data?.dayEffort?.effort, dayWorkouts, zones, dayWindow, nowEpoch) {
        summarizeDayStrainMetrics(dayScore, data?.dayEffort?.effort, dayWorkouts, zones.sumOf { it.minutes }, dayWindow, nowEpoch)
    }
    val distance = workoutDistanceKm(dayWorkouts)
    val doses = week?.days?.get(selectedDate.dayOfWeek.value - 1)?.doses.orEmpty()
    val targetText = "${GooseLogic.formatStrain(target.min)}–${GooseLogic.formatStrain(target.max)}"
    val remaining = when {
        dayStrain == null -> null
        dayStrain < target.min -> "${GooseLogic.formatStrain(target.min - dayStrain)} to go"
        dayStrain <= target.max -> "In range"
        else -> "Above range"
    }
    val isWeek = section == StrainSection.WEEK
    val edge = Modifier.padding(horizontal = GooseSpacing.PageEdge)
    GoosePageShell(
        title = if (section == null || isWeek) GooseGlossary.STRAIN else section.title,
        subtitle = if (isWeek) namedWeekSubtitle(range) else dates.weekdayDayMonth(selectedDate),
        onBack = { if (section == null) onBack() else onSection(null) },
        listState = if (section == null) dayList else rememberLazyListState(),
        trailing = if (isWeek) ({ NamedWeekArrows(selectedDate, range, todayDate, onSelectDate) }) else null,
        major = if (section == null) ({
            val scrubHolder = rememberGooseScrubState(series.datasetKey)
            GooseMajorInstrument(
                kicker = GooseGlossary.STRAIN,
                statusRight = "Low coverage".takeIf { data?.dayEffort?.effort?.lowCoverage == true },
                value = GooseLogic.formatStrainFromEffort(dayScore),
                unit = "/ 21",
                comparison = "Target $targetText",
                contextLine = listOfNotNull(prescriptionStateLabel(prescription.tone), remaining).joinToString(" · "),
                modifier = Modifier.testTag(STRAIN_MAJOR_TAG),
                plot = { plot ->
                    if (series.points.isEmpty()) {
                        Box(plot, contentAlignment = Alignment.CenterStart) {
                            Text(if (data == null) "Reading…" else "No heart rate recorded this day", style = GooseType.Caption.copy(color = tokens.contentTertiary))
                        }
                    } else {
                        GooseScrubbableChart(
                            series = series, modifier = plot, scrubHolder = scrubHolder,
                            showReadout = false, showRangeStrip = false, expandToFillParent = true,
                            customReadoutFor = { _, point -> strainDayReadout(point, dates, zone) },
                        )
                    }
                },
                readout = if (series.points.isNotEmpty()) ({
                    GooseMajorChartReadout(
                        series = series, scrubHolder = scrubHolder,
                        customReadoutFor = { _, point -> strainDayReadout(point, dates, zone) },
                    )
                }) else null,
                // Strap data is silent; the first other source the day's score drew on is named once.
                source = data?.day?.heroSource.orEmpty().firstNotNullOfOrNull { GooseSourceLabel.footerLabel(GooseSourceLabel.fromDaySource(it)) },
            )
        }) else null,
    ) {
        // if/else, not a null branch: `when` on the nullable enum NPE'd on ordinal() here (train B unit run).
        if (section == null) {
            item(key = "strain_everyday") {
                GooseStatStrip(
                    listOf(
                        GooseStatCell(GooseGlossary.STEPS, GooseMetricKey.Steps.formatValue(data?.steps?.value), onClick = { onOpenMetric(GooseMetricKey.Steps) }),
                        GooseStatCell(
                            GooseGlossary.CALORIES, data?.burn?.total?.let { GooseMetricKey.CaloriesBurned.formatValue(it) } ?: "No data",
                            data?.burn?.active?.let { "${String.format(Locale.US, "%,d", it.roundToInt())} active" },
                            onClick = { onOpenMetric(GooseMetricKey.CaloriesBurned) },
                        ),
                        // The cell stays when no workout has a distance (a dash), so the strip keeps three columns.
                        GooseStatCell(GooseGlossary.DISTANCE, GooseMetricKey.Distance.formatValue(distance, system = system),
                            distance?.let { "From workouts" }, onClick = distance?.let { { onOpenMetric(GooseMetricKey.Distance) } }),
                    ),
                    modifier = Modifier.testTag(STRAIN_BODY_TAG), showTopRule = false,
                )
            }
            item(key = "strain_target") {
                Column(edge) {
                    // Rest mode reads the same here as on Today: one status, from one store.
                    if (selectedDate == todayDate) GooseRestModeControl(toggle = false)
                    GooseRecordRow(
                        title = "Strain target", subtitle = "${prescriptionStateLabel(prescription.tone)} · target $targetText",
                        trailingText = remaining ?: "—", onClick = { onSection(StrainSection.LOAD) },
                    )
                    GooseHairlineDivider()
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        if (selectedDate == todayDate) GooseTextDoor(text = "Start activity", onClick = onStartActivity)
                        GooseTextDoor(text = "Add past activity", onClick = onAddPastActivity)
                    }
                    activityConfirmation()
                    dayWorkouts.take(1).forEach { w -> WorkoutRecord(workout = w, zone = zone, onClick = { onOpenWorkout(w) }) }
                }
            }
            item(key = "strain_sessions") {
                GooseStatStrip(
                    listOf(
                        GooseStatCell(summary.activeLabel, summary.activeDurationText, summary.activeSubText, onClick = { onOpenMetric(GooseMetricKey.ActiveMinutes) }),
                        GooseStatCell("Workouts", summary.workoutDurationText, summary.workoutSubText, onClick = { onOpenMetric(GooseMetricKey.WorkoutMinutes) }),
                        // Without a scored workout this cell would repeat the headline's day strain, so it appears only with a peak.
                        GooseStatCell(summary.strainLabel, summary.strainValueText, summary.strainSubText.ifEmpty { null }, onClick = { onOpenMetric(summary.peakMetric) }),
                    ).filter { it.label != "Day strain" },
                )
                dayCoverageFraction(data?.dayEffort?.effort?.creditedMinutes, dayWindow, nowEpoch)
                    ?.takeIf { data?.dayEffort?.effort?.lowCoverage == true }?.let {
                        GooseKeyValueRow(key = "Heart rate coverage", value = GooseLogic.formatPercent(it * 100.0),
                            valueColor = tokens.signalWarning, showRule = false, modifier = edge)
                    }
            }
            // Everything on board that day, carried-over compounds included, with cleared-by times.
            item(key = "strain_doses") { StrainPkActivitiesHost(selectedDate, dayWorkouts, coreRevision, zone, onOpenDoseDetail, onOpenBodyLoadPk) }
            item(key = "strain_doors") {
                Column(edge) {
                    if (sports.profiles.isNotEmpty()) {
                        GooseRecordRow(title = "All sports", trailingText = "${sports.profiles.size} sports", onClick = { onSection(StrainSection.SPORT) })
                        GooseHairlineDivider()
                    }
                    val entryCount = buildList {
                        add(GooseLogic.formatSessionCount(dayWorkouts.size).lowercase())
                        if (doses.isNotEmpty()) add(weekCount(doses.size, "dose"))
                    }.joinToString(" · ")
                    GooseRecordRow(title = "All activities", trailingText = entryCount, onClick = { onSection(StrainSection.ACTIVITIES) })
                    GooseHairlineDivider()
                    GooseRecordRow(title = "Week and 8 weeks",
                        trailingText = week?.history?.lastOrNull()?.averageStrain?.let { "${GooseLogic.formatStrain(it)} avg" } ?: "—",
                        onClick = { onSection(StrainSection.WEEK) })
                    GooseHairlineDivider()
                    GooseRecordRow(title = "Full-day timeline", trailingText = dates.weekdayDayMonth(selectedDate), onClick = onOpenTimeline)
                    if (week?.days?.any { it.doses.isNotEmpty() } == true) {
                        GooseHairlineDivider()
                        GooseRecordRow(title = "Substances week", trailingText = weekCount(week.days.sumOf { it.doses.size }, "dose"), onClick = onOpenSubstancesWeek)
                    }
                }
            }
            item(key = "strain_method") {
                MethodWorkingDisclosure(
                    GooseMethodWorking(
                        summary = "Strain adds up time in each heart-rate zone, weighted by how hard the zone is, on a 0 to 21 scale.",
                        rows = listOfNotNull(
                            "Zones" to GooseWorkoutHrMath.zoneBasisLine(zoneModel),
                            load?.cardioLane?.primaryMetric?.let { "Cardio load, 7 days" to it },
                            "Time in zones" to GooseLogic.formatDurationMinutes(zones.sumOf { it.minutes }),
                        ),
                    ),
                )
            }
        } else if (section == StrainSection.WEEK) {
            item(key = "strain_week") {
                NamedWeekPanel(week, selectedDate, todayDate, false, onSelectDate, onRetry, history, { history = it },
                    target = data?.let { target.min..target.max }, onOpenWorkout = onOpenWorkout,
                    onOpenDose = { onOpenDoseDetail(it, selectedDate.toEpochDay()) })
            }
        } else if (section == StrainSection.LOAD) {
            item(key = "load_readiness") {
                GooseSection(title = "Readiness for load") {
                    data?.day?.charge?.let { GooseKeyValueRow(key = GooseGlossary.RECOVERY, value = GooseLogic.formatPercent(it)) }
                    data?.trainingLoad?.takeIf { it.nightsRead > 0 }?.let { nights ->
                        GooseKeyValueRow(key = "Strained recovery", value = "${nights.strainedNights} of ${nights.nightsRead} nights")
                        if (nights.flaggingOnLatestNight.isNotEmpty()) {
                            GooseKeyValueRow(key = "Latest night", value = GooseTrainingPrescriptionEngine.formatFlaggedVitals(nights.flaggingOnLatestNight))
                        }
                    }
                    GooseKeyValueRow(key = "Target strain", value = targetText)
                    GooseKeyValueRow(key = "Remaining to target low", value = GooseLogic.formatStrain(dayStrain?.let { (target.min - it).coerceAtLeast(0.0) }), showRule = false)
                }
            }
            item(key = "load_zones") { HeartRateZones(zones, basis = GooseWorkoutHrMath.zoneBasisLine(zoneModel)) }
            if (load != null) item(key = "load_balance") { TrainingLoadBalance(load, onDecideAmbiguousPair) }
            if (muscles != null && (muscles.items.isNotEmpty() || muscles.unattributedSets > 0 || muscles.trackedExerciseCount > 0)) {
                item(key = "load_muscles") { MuscleFreshnessOverview(muscles, onOpenProgression, onOpenMuscleProgression) }
            }
        } else if (section == StrainSection.ACTIVITIES) {
            // Start and Add past live on the day page; this list is the day's sessions and doses.
            item(key = "activities_confirm") { activityConfirmation() }
            item(key = "activities_recorded") {
                RecordedActivities(selectedDate, zone, dayWorkouts, data?.strengthReport,
                    onStartActivity = if (selectedDate == todayDate) onStartActivity else onAddPastActivity, onOpenWorkout = onOpenWorkout)
            }
            item(key = "activities_doses") { StrainPkActivitiesHost(selectedDate, dayWorkouts, coreRevision, zone, onOpenDoseDetail, onOpenBodyLoadPk) }
        } else {
            item(key = "sport_cost") { SportCostSummary(sports) }
        }
    }
}

internal const val STRAIN_MAJOR_TAG = "strain_major"
internal const val STRAIN_BODY_TAG = "strain_body"

internal fun prescriptionStateLabel(tone: PrescriptionTone): String = when (tone) {
    PrescriptionTone.OPTIMAL_LOCKED -> "On target"
    PrescriptionTone.PRIMED -> GooseGlossary.RECOVERY_PRIMED
    PrescriptionTone.STEADY -> GooseGlossary.RECOVERY_STEADY
    PrescriptionTone.CAUTION -> "Hold back"
    PrescriptionTone.RESTORATIVE -> "Recover"
    PrescriptionTone.CALIBRATING -> "Calibrating"
}

/** The pages under the day page. An enum of states, not a widget. */
internal enum class StrainSection(val title: String) {
    ACTIVITIES("Activities"), LOAD("Training load"), SPORT("Sport comparison"), WEEK("Week"),
}

/** The day's recorded sessions, each a door to its page; a session that set a record says so. */
@Composable
private fun RecordedActivities(
    selectedDate: LocalDate,
    zone: ZoneId,
    dayWorkouts: List<WorkoutRow>,
    strengthReport: CoreTrainingReports.Strength?,
    onStartActivity: () -> Unit,
    onOpenWorkout: (WorkoutRow) -> Unit,
) {
    val dates = rememberGooseDateFormats()
    GooseSection(title = "Recorded activities", trailingDoor = "${dayWorkouts.size} logged") {
        if (dayWorkouts.isEmpty()) {
            GooseStatusStrip(
                title = "No activities recorded",
                detail = "Start a live workout or add a past session for ${dates.weekdayDayMonth(selectedDate)}",
                actionLabel = "Start", onAction = onStartActivity,
            )
        } else {
            val page = WeekEntryPage(dayWorkouts, selectedDate.toEpochDay(), "Sessions")
            page.forEachIndexed { i, w ->
                val records = remember(w, strengthReport) { StrengthSessionHighlightResolver.countEarnedRecordsForWorkout(w, strengthReport) }
                WorkoutRecord(workout = w, zone = zone, onClick = { onOpenWorkout(w) },
                    note = if (records == 1) "1 new record" else "$records new records".takeIf { records > 1 })
                if (i < page.lastIndex) GooseHairlineDivider()
            }
        }
    }
}
