package com.noop.ui.strain

import com.noop.prefs.UnitSystem
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import com.noop.ui.biohack.WorkoutSubstancesBlock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.GooseLogic
import com.noop.ui.biohack.WorkoutPkLoadResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.noop.ui.designsystem.GooseUnderlineTabs
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.noop.analytics.EffortScore
import androidx.compose.ui.platform.LocalContext
import com.noop.core.CoreFeatures
import com.noop.core.CoreWorkoutEffort
import com.noop.data.WorkoutRow
import com.noop.ui.UnitFormatter
import com.noop.ui.WorkoutEditing
import com.noop.ui.designsystem.GooseConfirmDialog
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
import com.noop.ui.designsystem.GooseStepperRow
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
import kotlin.math.roundToInt

/** Test tag on the page's one major: the heart-rate trace with the strain headline and its readout. */
internal const val WORKOUT_MAJOR_TAG = "workout_major"

/**
 * One session on the page shell: the heart-rate trace as the major with Strain as its headline, one strip of
 * figures under a single hairline, the zones on one leading column, then the rest of the session.
 */
@Composable
internal fun WorkoutSessionContent(
    workout: WorkoutRow,
    workoutDate: LocalDate,
    zone: ZoneId,
    loaded: WorkoutDetailLoaded,
    derived: WorkoutDetailDerived,
    pkLoad: WorkoutPkLoadResult,
    distanceUnitSystem: com.noop.prefs.UnitSystem,
    scrubTimestampSec: Long? = null,
    currentRpe: Int?,
    canEditOrDelete: Boolean,
    previousSessions: List<WorkoutRow>,
    onBack: () -> Unit,
    onPreviousSessions: (() -> Unit)?,
    onScrubTimestampChanged: (Long?) -> Unit,
    onSelectRpe: (Int?) -> Unit,
    onOpenExerciseProgression: (String?) -> Unit,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: (epochDay: Long) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val durationS = (workout.durationS ?: (workout.endTs - workout.startTs).toDouble()).coerceAtLeast(1.0)
    val manual = WorkoutEditing.classify(workout.source) == com.noop.ui.WorkoutSource.MANUAL
    // The figures under the trace show these same two numbers.
    val (hrAvg, hrMax) = remember(loaded.hrSamples, workout) {
        GooseWorkoutHrMath.headerAvgMax(workout.avgHr, workout.maxHr, manual, GooseWorkoutHrMath.windowStats(loaded.hrSamples, workout.startTs, workout.endTs))
    }
    // A session that was scored (an import with strain but no stored average or peak) is counted, so it never says otherwise.
    val hasHr = GooseWorkoutHrMath.hasHeartRate(hrAvg, hrMax) || (workout.strain ?: 0.0) > 0.0
    val recovery = derived.hrrGeometry
    val zoneModel = derived.zoneBreakdown.zoneModel
    val series = remember(derived.datasetKey, loaded.hrSamples, recovery, pkLoad.doseTickEpochs, dates) {
        workoutHrSeries(derived.datasetKey, loaded.hrSamples, recovery.viewport, workout.endTs, zoneModel, recovery, pkLoad.doseTickEpochs, zone, dates)
    }
    val startInstant = Instant.ofEpochSecond(workout.startTs)
    val endInstant = Instant.ofEpochSecond(workout.endTs)
    val details = workoutDetailRows(workout, loaded.workoutEffort, zone, distanceUnitSystem)
    val splits = loaded.splits?.takeIf { shownSplits(it).isNotEmpty() }
    val paceSeries = remember(derived.datasetKey, splits, loaded.splitsUnit) {
        splits?.let { workoutPaceSeries(derived.datasetKey, it, loaded.splitsUnit) }
    }
    // 06e: decided from the route's own data, never from whether a split row survived (a short timed route has none).
    val untimedRoute = isUntimedRoute(loaded.routePoints, loaded.routeTrack)
    val views = workoutMajorViews(hasTrace = series.points.isNotEmpty(), hasPace = paceSeries != null)
    var view by rememberSaveable(views) { mutableStateOf(views.firstOrNull() ?: WorkoutMajorView.HEART_RATE) }
    val routeContext = sessionRouteContext(
        duration = GooseLogic.formatDurationMinutes(workout.sessionMinutes()),
        distance = (splits?.totalDistanceM ?: workout.distanceM)?.takeIf { it > 0.0 }?.let { UnitFormatter.distanceFromMeters(it, distanceUnitSystem) },
        moving = splits != null,
        avgHr = hrAvg.takeIf { hasHr },
    )
    GoosePageShell(
        title = WorkoutEditing.displaySport(workout.sport),
        subtitle = listOf(dates.weekdayDayMonth(workoutDate), dates.timeRange(startInstant, endInstant, zone)).joinToString(" · "),
        onBack = onBack,
        major = {
            val scrubHolder = rememberGooseScrubState(series.datasetKey)
            val tabs: (@Composable () -> Unit)? = if (views.size > 1) ({
                GooseUnderlineTabs(items = views.map { it to it.label }, selected = view, onSelect = { view = it })
            }) else null
            val pace = paceSeries
            if (view == WorkoutMajorView.PACE && pace != null && splits != null) {
                val paceScrub = rememberGooseScrubState(pace.datasetKey)
                GooseMajorInstrument(
                    kicker = "${WorkoutEditing.displaySport(workout.sport)} · Pace",
                    statusRight = "GPS",
                    value = UnitFormatter.paceFromSecPerKm(splits.activeSeconds / splits.totalDistanceM * 1000.0, loaded.splitsUnit).substringBefore(' '),
                    unit = "/${UnitFormatter.distanceUnit(loaded.splitsUnit)}",
                    contextLine = routeContext,
                    tabs = tabs,
                    modifier = Modifier.testTag(WORKOUT_MAJOR_TAG),
                    plot = { plot ->
                        GooseScrubbableChart(
                            series = pace, modifier = plot, scrubHolder = paceScrub,
                            showReadout = false, showRangeStrip = false, expandToFillParent = true,
                            customReadoutFor = { _, point -> workoutPaceReadout(point, loaded.splitsUnit) },
                        )
                    },
                    readout = {
                        GooseMajorChartReadout(series = pace, scrubHolder = paceScrub, customReadoutFor = { _, point -> workoutPaceReadout(point, loaded.splitsUnit) })
                    },
                    source = listOfNotNull("GPS", loaded.routePoints?.size?.let { "$it fixes" }, "no heart rate recorded".takeIf { !hasHr }).joinToString(" · "),
                )
            } else GooseMajorInstrument(
                kicker = GooseGlossary.STRAIN,
                value = if (hasHr) GooseLogic.formatStrainFromEffort(workout.strain) else "—",
                unit = "/ 21".takeIf { hasHr },
                contextLine = GooseSourceLabel.workoutManualNoHrNote(hasHr = hasHr, strain = workout.strain)?.takeIf { manual }
                    ?: routeContext
                    ?: "No heart rate, not counted in strain".takeIf { !hasHr },
                tabs = tabs,
                source = untimedRouteSource(untimedRoute, hasHr, loaded.hrGrainTag),
                modifier = Modifier.testTag(WORKOUT_MAJOR_TAG),
                plot = { plot ->
                    if (series.points.isEmpty()) {
                        Box(plot, contentAlignment = Alignment.CenterStart) {
                            Text("No heart rate trace", style = GooseType.Body.copy(color = tokens.contentTertiary))
                        }
                    } else {
                        Column(plot) {
                            Row(Modifier.fillMaxWidth()) {
                                Spacer(Modifier.weight(1f))
                                Text("bpm", style = GooseType.Caption.copy(color = tokens.contentSecondary))
                            }
                            GooseScrubbableChart(
                                series = series, modifier = Modifier.fillMaxWidth().weight(1f), scrubHolder = scrubHolder,
                                showReadout = false, showRangeStrip = false, expandToFillParent = true,
                                onActiveIndexChanged = { i -> onScrubTimestampChanged(i?.let { series.points.getOrNull(it)?.epochS }) },
                                customReadoutFor = { _, point -> workoutHrReadout(point, workout.startTs, workout.endTs, zoneModel, zone, dates) },
                            )
                        }
                    }
                },
                readout = if (series.points.isNotEmpty()) ({
                    GooseMajorChartReadout(
                        series = series, scrubHolder = scrubHolder,
                        customReadoutFor = { _, point -> workoutHrReadout(point, workout.startTs, workout.endTs, zoneModel, zone, dates) },
                    )
                }) else null,
            )
        },
    ) {
        item(key = "figures", contentType = "figures") {
            // One hairline: the divider above; the strip draws no top rule of its own.
            GooseHairlineDivider()
            GooseStatStrip(
                listOf(
                    GooseStatCell("Duration", GooseLogic.formatDurationMinutes(workout.sessionMinutes())),
                    GooseStatCell("Avg HR", hrAvg?.let { "$it bpm" } ?: "—"),
                    GooseStatCell("Max HR", hrMax?.let { "$it bpm" } ?: "—"),
                ),
                showTopRule = false,
            )
        }
        item(key = "zones", contentType = "panel") {
            HeartRateZones(
                zones = WorkoutZoneMath.sessionZoneRows(derived.zoneBreakdown.slices, workout.sessionMinutes(), derived.zoneBreakdown.noReadingMin),
                basis = GooseWorkoutHrMath.zoneBasisLine(zoneModel),
                emptyText = if (loaded.hrSamples.isNotEmpty()) "Heart rate stayed below zone 1"
                else derived.zoneBreakdown.refusalTag?.let { "Zones unavailable · ${it.lowercase()}" } ?: "No data",
            )
        }
        item(key = "method", contentType = "row") {
            MethodWorkingDisclosure(
                GooseMethodWorking(
                    summary = "Strain weights the time in each heart-rate zone by how hard the zone is.",
                    rows = listOfNotNull(
                        loaded.hrGrainTag.removeSuffix(" average").takeIf { it.isNotBlank() }?.let { "Each point on the trace" to it },
                        "Recovery after 60 s" to (if (recovery.isMeasured) recovery.statusLabel else "Not measured" + (recovery.refusalTag?.let { " · ${it.lowercase()}" } ?: "")),
                        "Zones" to GooseWorkoutHrMath.zoneBasisLine(zoneModel),
                        loaded.workoutEffort?.peakHeld?.let { "Peak heart rate held" to "$it bpm" },
                    ),
                ),
            )
        }
        if (isStrengthSportName(workout.sport) || currentRpe != null) item(key = "rpe", contentType = "row") {
            GooseStepperRow(
                title = "Strength effort", subtitle = "How hard it felt, 1 to 10",
                valueText = currentRpe?.let { "$it of 10" } ?: "Not rated",
                onDecrement = { onSelectRpe(currentRpe?.let { if (it > 1) it - 1 else null }) },
                onIncrement = { onSelectRpe(((currentRpe ?: 0) + 1).coerceAtMost(10)) },
                canDecrement = currentRpe != null, canIncrement = (currentRpe ?: 0) < 10,
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
            )
            val strengthBonusOn = CoreFeatures.effortStrengthBonus(LocalContext.current)
            strainLaneCells(workout.strain.takeIf { hasHr }, workout.sport, loaded.sessionDetail?.kind, currentRpe,
                            workout.sessionMinutes(), strengthBonusIncluded = strengthBonusOn)
                .takeIf { it.isNotEmpty() }?.let { GooseStatStrip(it, showTopRule = false, showBottomRule = false) }
            GooseHairlineDivider()
        }
        if (details.isNotEmpty()) item(key = "details", contentType = "panel") {
            GooseSection(title = "Session details") {
                details.forEachIndexed { i, (key, value, warn) ->
                    GooseKeyValueRow(key = key, value = value, valueColor = if (warn) tokens.signalWarning else tokens.contentPrimary, showRule = i < details.lastIndex)
                }
            }
        }
        loaded.sessionDetail?.takeIf { it.groups.isNotEmpty() }?.let { strength ->
            item(key = "strength", contentType = "panel") {
                StrengthLedger(strength, loaded.strengthReport, loaded.trainingSnapshot, zone, onOpenExerciseProgression)
            }
        }
        if (loaded.routeTrack.size >= 2) item(key = "route", contentType = "panel") {
            WorkoutRoute(loaded.routeTrack, workout.startTs, durationS, workout.distanceM, scrubTimestampSec, distanceUnitSystem)
        }
        if (loaded.routeTrack.size >= 2 || loaded.routePoints != null) item(key = "splits", contentType = "panel") {
            WorkoutSplits(loaded.splits, loaded.splitsUnit, workout.distanceM, untimedRoute)
        }
        loaded.sailingReport?.let { sailing -> item(key = "sailing", contentType = "panel") { SailingSession(sailing) } }
        // Recovery: what this sport usually costs the next morning.
        loaded.sportBounceBack?.let { profile ->
            item(key = "sport_cost", contentType = "panel") { SportCost(profile, loaded.sessionBounceComparison) }
        }
        // During: what was on board at the start.
        pkLoad.snapshot?.takeIf { it.activeCompounds.isNotEmpty() || pkLoad.doseTickEpochs.isNotEmpty() }?.let { onBoard ->
            item(key = "on_board", contentType = "panel") {
                WorkoutSubstancesBlock(onBoard, workoutDate.toEpochDay(), zone, onOpenDoseDetail, onOpenBodyLoadPk = { onOpenBodyLoadPk(workoutDate.toEpochDay()) })
            }
        }
        if (previousSessions.isNotEmpty()) item(key = "previous", contentType = "panel") {
            if (onPreviousSessions != null) {
                // The list is one tap away; this row carries its count.
                GooseRecordRow(
                    title = "Previous sessions", trailingText = "${previousSessions.size}",
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge), onClick = onPreviousSessions,
                )
            } else GooseSection(title = "Previous sessions") {
                previousSessions.take(2).forEach { w -> WorkoutRecord(workout = w, zone = zone, note = dates.dayMonth(Instant.ofEpochSecond(w.startTs).atZone(zone).toLocalDate())) }
            }
        }
        if (canEditOrDelete) item(key = "edit_delete", contentType = "actions") {
            Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge), horizontalArrangement = Arrangement.SpaceBetween) {
                GooseTextDoor(text = "Edit activity", onClick = onEdit)
                GooseTextDoor(text = "Delete activity", onClick = onDelete)
            }
        }
    }
}

/** The session major's two views; a view with nothing to draw is not offered (A13). */
internal enum class WorkoutMajorView(val label: String) { HEART_RATE("Heart rate"), PACE("Pace") }

/** Heart rate when there is a trace, Pace when there are timed splits; a session with neither shows the empty HR major. */
internal fun workoutMajorViews(hasTrace: Boolean, hasPace: Boolean): List<WorkoutMajorView> =
    listOfNotNull(WorkoutMajorView.HEART_RATE.takeIf { hasTrace }, WorkoutMajorView.PACE.takeIf { hasPace })

/** A route drawn from an imported polyline only: no fix carries its own time (06e). */
internal fun isUntimedRoute(routePoints: List<com.noop.location.RoutePoint>?, routeTrack: List<TimedRoutePoint>): Boolean =
    routePoints == null && routeTrack.size >= 2

/** The major's source line for an untimed route: the HR grain only when there is heart rate (B3); null otherwise. */
internal fun untimedRouteSource(untimedRoute: Boolean, hasHr: Boolean, hrGrain: String): String? =
    if (!untimedRoute) null
    else listOfNotNull(hrGrain.takeIf { hasHr && it.isNotBlank() }, "imported route, timestamps unavailable").joinToString(" · ")

/**
 * "52 min · 10.0 km moving · avg 147 bpm" for a session with a distance; null without one. `moving` only when the
 * distance came from timed splits (it excludes paused stretches); without heart rate the last clause says why strain is
 * missing.
 */
internal fun sessionRouteContext(duration: String, distance: String?, moving: Boolean, avgHr: Int?): String? {
    distance ?: return null
    return listOf(duration, if (moving) "$distance moving" else distance, avgHr?.let { "avg $it bpm" } ?: "strain needs heart rate")
        .joinToString(" · ")
}

@Composable
internal fun ConfirmWorkoutDelete(workoutDate: LocalDate, error: String?, busy: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val tokens = GooseTheme.tokens
    GooseConfirmDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete activity?", style = GooseType.CardTitle) },
        text = {
            Column {
                Text("Removes this session and rescores the day's strain for ${rememberGooseDateFormats().longDay(workoutDate)}.", style = GooseType.Body)
                error?.let { Text(it, Modifier.padding(top = GooseSpacing.S8), style = GooseType.Body.copy(color = tokens.signalWarning)) }
            }
        },
        confirmButton = { GooseTextDoor(if (busy) "Deleting…" else "Delete", onClick = if (busy) null else onConfirm) },
        dismissButton = { GooseTextDoor("Cancel", onClick = onDismiss) },
    )
}

/**
 * Cardio (the hero's own Strain, heart rate only) and Muscular (+Y on 0–21: what the explicit RPE's strength load would
 * add to this session on its own) for a rated lifting session, as the core credits one: fused kind `strength`, a lifting
 * sport (`EffortScore.isStrengthLifting`) and an RPE in 1..10. Never a total: the strength load joins the DAY load before
 * the curve, and only with the Lab switch on, so Muscular is captioned with whether the day counts it. Empty otherwise.
 */
internal fun strainLaneCells(
    cardioEffort: Double?, sport: String, fusedKind: String?, rpe: Int?, minutes: Double, strengthBonusIncluded: Boolean,
): List<GooseStatCell> {
    val cardio = cardioEffort?.takeIf { it.isFinite() } ?: return emptyList()
    if (fusedKind != "strength") return emptyList()
    val withStrength = EffortScore.effortWithStrength(cardio, sport, rpe, minutes) ?: return emptyList()
    val cardio21 = GooseLogic.effortToWhoopStrain(cardio) ?: return emptyList()
    val muscular21 = (GooseLogic.effortToWhoopStrain(withStrength) ?: return emptyList()) - cardio21
    return listOf(
        GooseStatCell("Cardio", GooseLogic.formatStrain(cardio21)),
        GooseStatCell("Muscular", "+" + GooseLogic.formatStrain(muscular21),
                      sub = if (strengthBonusIncluded) "Added to day load" else "Not in day Strain"),
    )
}

/** The session's extra figures as key, value and whether the value is a warning. */
private fun workoutDetailRows(
    workout: WorkoutRow,
    workoutEffort: CoreWorkoutEffort.WorkoutEffort?,
    zone: ZoneId,
    distanceUnitSystem: com.noop.prefs.UnitSystem,
): List<Triple<String, String, Boolean>> = buildList {
    workout.energyKcal?.let { add(Triple("Energy incl. resting", "${it.roundToInt()} kcal", false)) }
    if ((workout.distanceM ?: 0.0) > 0.0) {
        add(Triple("Distance", UnitFormatter.distanceFromMeters(workout.distanceM!!, distanceUnitSystem), false))
    }
    GooseLogic.formatPeakHeld(workoutEffort?.peakHeld)?.let { add(Triple("Peak HR held", it, false)) }
    GooseLogic.formatHrr60(workoutEffort?.hrr60)?.let { add(Triple("Recovery in 60 s", it, false)) }
    GooseLogic.formatTrimWindow(workoutEffort?.trim, zone)?.let { add(Triple("Active window", it, false)) }
    GooseLogic.formatCoveragePercent(workoutEffort?.effort?.coverage, workoutEffort?.effort?.lowCoverage == true)
        ?.let { add(Triple("Heart rate coverage", it, true)) }
}

