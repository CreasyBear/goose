package com.noop.ui.goose

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Biotech
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.noop.BuildConfig
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DemoPkScenario
import com.noop.biohack.DemoPkScenarios
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkActiveWindowSnapshot
import com.noop.biohack.PkDayContextTag
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkStepMarker
import com.noop.biohack.pk.PkCurveResult
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreSleepEpochs
import com.noop.core.runCatchingCancellable
import com.noop.data.WorkoutRow
import com.noop.ui.logicalDayNow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

// =============================================================================
// RC-H10 LANE 3B: BIDIRECTIONAL PK SURFACE WIRING HELPERS & LEAF HOSTS
// =============================================================================

internal sealed interface TodayChronologicalActivity {
    val sortEpochSec: Long
    val stableKey: String
    val contentType: String

    data class Workout(val workout: WorkoutRow) : TodayChronologicalActivity {
        override val sortEpochSec: Long get() = workout.startTs
        override val stableKey: String
            get() = "workout_${workout.deviceId}_${workout.source}_${workout.sport}_${workout.startTs}_${workout.endTs}"
        override val contentType: String get() = "activity_row"
    }

    data class Dose(val dose: GoosePkActivityRowModel) : TodayChronologicalActivity {
        override val sortEpochSec: Long get() = dose.takenAtEpochSec
        override val stableKey: String get() = "pk_dose_${dose.doseId}"
        override val contentType: String get() = "pk_activity_row"
    }
}

/** Merges Today workouts and PK dose activities onto a single descending chronological spine. */
internal fun interleaveTodayActivities(
    workouts: List<WorkoutRow>,
    doses: List<GoosePkActivityRowModel>,
): List<TodayChronologicalActivity> = buildList(workouts.size + doses.size) {
    workouts.forEach { add(TodayChronologicalActivity.Workout(it)) }
    doses.forEach { add(TodayChronologicalActivity.Dose(it)) }
}.sortedByDescending { it.sortEpochSec }

/**
 * Formats a calm carryover subtitle for Today when zero doses were logged today,
 * yet prior-day carryover or an active weekly depot remains in the 24h snapshot.
 */
internal fun formatActiveCarryoverSummary(
    snapshot: Pk24hSnapshot,
    nowEpochSec: Long,
): String? {
    if (snapshot.todayDoses.isNotEmpty()) return null
    val specsById = snapshot.allCompounds.associateBy { it.id }
    val parts = mutableListOf<String>()
    for ((cid, curve) in snapshot.curvesByCompoundId) {
        val spec = specsById[cid]
        val name = formatConsumerCompoundName(cid, spec?.name ?: cid)
        when (curve) {
            is PkCurveResult.SystemicMassCurve -> {
                val pt = curve.points.minByOrNull { abs(it.epochSec - nowEpochSec) } ?: continue
                val hi = pt.centralHighCanonical ?: pt.centralCanonical
                val thresh = (spec?.clearanceThresholdCanonical ?: 1.0).coerceAtLeast(0.05)
                if (hi >= thresh) {
                    val lo = pt.centralLowCanonical ?: pt.centralCanonical
                    val range = formatRangeForUnit(lo, pt.centralCanonical, hi, curve.displayUnit, curve.isRibbonCollapsed)
                    val isWeekly = (spec?.halfLifeHours ?: 0.0) > 24.0
                    if (isWeekly) {
                        val lastDose = snapshot.lookbackDoses
                            .filter { resolveCanonicalPkCompoundId(it.compoundId, snapshot.allCompounds) == cid }
                            .maxByOrNull { it.takenAtEpochSec }
                        val daysPost = lastDose?.let {
                            ((nowEpochSec - it.takenAtEpochSec).coerceAtLeast(0L) / 86_400L).toInt()
                        }
                        val dayTag = daysPost?.let { " Day $it ·" }.orEmpty()
                        parts.add("$name$dayTag $range est.")
                    } else {
                        parts.add("$name $range now")
                    }
                }
            }
            is PkCurveResult.EthanolBacCurve -> {
                val pt = curve.points.minByOrNull { abs(it.epochSec - nowEpochSec) } ?: continue
                val hi = pt.mmHighGdL ?: pt.michaelisMentenGdL
                if (hi >= 0.005) {
                    val lo = pt.mmLowGdL ?: pt.michaelisMentenGdL
                    parts.add("$name ${formatBacRange2Dec(lo, pt.michaelisMentenGdL, hi)} now")
                }
            }
            else -> Unit
        }
        if (parts.size >= 2) break
    }
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}

/** Computes `"OVERLAPS SESSION"` badges for Strain Detail doses active during a recorded workout. */
internal fun computeWorkoutOverlapBadges(
    snapshot: Pk24hSnapshot,
    workouts: List<WorkoutRow>,
): Map<String, String> {
    if (workouts.isEmpty() || snapshot.todayDoses.isEmpty()) return emptyMap()
    val specsById = snapshot.allCompounds.associateBy { it.id }
    val out = mutableMapOf<String, String>()
    for (dose in snapshot.todayDoses) {
        if (dose.doseUnknown) continue
        val resolvedId = resolveCanonicalPkCompoundId(dose.compoundId, snapshot.allCompounds) ?: dose.compoundId
        val spec = specsById[resolvedId]
        val curve = snapshot.curvesByCompoundId[resolvedId] ?: continue
        val activeDuringAny = workouts.any { w ->
            if (dose.takenAtEpochSec > w.endTs) return@any false
            when (curve) {
                is PkCurveResult.SystemicMassCurve -> {
                    val thresh = (spec?.clearanceThresholdCanonical ?: 1.0).coerceAtLeast(0.05)
                    curve.points.any { pt ->
                        pt.epochSec in w.startTs..w.endTs &&
                            (pt.centralHighCanonical ?: pt.centralCanonical) >= thresh
                    }
                }
                is PkCurveResult.EthanolBacCurve -> {
                    curve.points.any { pt ->
                        pt.epochSec in w.startTs..w.endTs &&
                            (pt.mmHighGdL ?: pt.michaelisMentenGdL) >= 0.005
                    }
                }
                is PkCurveResult.PhaseEnvelopeCurve -> {
                    curve.points.any { pt ->
                        pt.epochSec in w.startTs..w.endTs &&
                            (pt.centralHighCanonical ?: pt.centralCanonical) >= 0.15
                    }
                }
                else -> false
            }
        }
        if (activeDuringAny) {
            out[dose.id] = "OVERLAPS WORKOUT"
        }
    }
    return out
}

/** Compact dose tick descriptor drawn on Layer 1 of `GooseDayStressHrChart`. */
data class DayTimelineDoseTick(
    val doseId: String,
    val takenAtEpochSec: Long,
    val title: String,
    val colorRole: PkSeriesColorRole,
)

/** Extracts today's logged dose timestamps + semantic series color roles for the 24h Day Timeline chart. */
internal fun buildDayTimelineDoseTicks(snapshot: Pk24hSnapshot?): List<DayTimelineDoseTick> {
    if (snapshot == null || snapshot.todayDoses.isEmpty()) return emptyList()
    val specsById = snapshot.allCompounds.associateBy { it.id }
    return snapshot.todayDoses
        .sortedBy { it.takenAtEpochSec }
        .mapIndexed { idx, dose ->
            val cid = resolveCanonicalPkCompoundId(dose.compoundId, snapshot.allCompounds) ?: dose.compoundId
            val spec = specsById[cid]
            DayTimelineDoseTick(
                doseId = dose.id,
                takenAtEpochSec = dose.takenAtEpochSec,
                title = formatConsumerDoseTitle(dose, spec),
                colorRole = pkSeriesColorRoleFor(cid, idx),
            )
        }
}

/**
 * Formats a concise active-compound suffix for `GooseDayStressHrChart`'s scrub HUD at [epochSec],
 * e.g. `"Caffeine 55–95 mg est."`, or `null` when zero kinetic compounds are active.
 */
internal fun formatActivePkSummaryAtEpoch(
    snapshot: Pk24hSnapshot?,
    epochSec: Long,
): String? {
    if (snapshot == null || snapshot.curvesByCompoundId.isEmpty()) return null
    val specsById = snapshot.allCompounds.associateBy { it.id }
    val parts = mutableListOf<String>()
    for ((cid, curve) in snapshot.curvesByCompoundId) {
        val spec = specsById[cid]
        val name = formatConsumerCompoundName(cid, spec?.name ?: cid)
        when (curve) {
            is PkCurveResult.SystemicMassCurve -> {
                val pt = curve.points.minByOrNull { abs(it.epochSec - epochSec) } ?: continue
                val hi = pt.centralHighCanonical ?: pt.centralCanonical
                val thresh = (spec?.clearanceThresholdCanonical ?: 1.0).coerceAtLeast(0.05)
                if (hi >= thresh) {
                    val lo = pt.centralLowCanonical ?: pt.centralCanonical
                    val range = formatRangeForUnit(lo, pt.centralCanonical, hi, curve.displayUnit, curve.isRibbonCollapsed)
                    val suffix = if (curve.isRibbonCollapsed) range else "$range est."
                    parts.add("$name $suffix")
                }
            }
            is PkCurveResult.EthanolBacCurve -> {
                val pt = curve.points.minByOrNull { abs(it.epochSec - epochSec) } ?: continue
                val hi = pt.mmHighGdL ?: pt.michaelisMentenGdL
                if (hi >= 0.005) {
                    val lo = pt.mmLowGdL ?: pt.michaelisMentenGdL
                    parts.add("$name ${formatBacRange2Dec(lo, pt.michaelisMentenGdL, hi)}")
                }
            }
            else -> Unit
        }
        if (parts.size >= 2) break
    }
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}

private val PK_MARKER_ELIGIBLE_METRICS: Set<GooseMetricKey> = setOf(
    GooseMetricKey.RestingHr,
    GooseMetricKey.Hrv,
    GooseMetricKey.Charge,
    GooseMetricKey.SleepMinutes,
    GooseMetricKey.DeepMinutes,
    GooseMetricKey.RemMinutes,
    GooseMetricKey.RespRate,
)

private val PK_MARKER_ELIGIBLE_RANGES: Set<GooseChartRange> = setOf(
    GooseChartRange.D14,
    GooseChartRange.D30,
    GooseChartRange.D90,
)

/** Returns true iff Weeks-timescale PK dose-step markers are eligible for `(metric, range)`. */
internal fun isMetricPkMarkerEligible(metric: GooseMetricKey, range: GooseChartRange): Boolean =
    metric in PK_MARKER_ELIGIBLE_METRICS && range in PK_MARKER_ELIGIBLE_RANGES

/**
 * Projects [PkStepMarker] entries onto a multi-week [ChartPoint] series' X-axis fractions (`[0.0, 1.0]`).
 * Matches daily points by `endDay` or date range `[startDay, endDay]`, falling back to linear day interpolation.
 */
internal fun mapPkStepMarkersToChartMarkers(
    stepMarkers: List<PkStepMarker>,
    points: List<ChartPoint>,
): List<ChartMarker> {
    if (stepMarkers.isEmpty() || points.isEmpty()) return emptyList()
    val firstDay = points.firstNotNullOfOrNull { it.day ?: it.endDay }
    val lastDay = points.lastOrNull { (it.endDay ?: it.day) != null }?.let { it.endDay ?: it.day }
    val spanDays = if (firstDay != null && lastDay != null) {
        (lastDay.toEpochDay() - firstDay.toEpochDay()).coerceAtLeast(1L).toDouble()
    } else null

    return stepMarkers.mapNotNull { marker ->
        val day = try {
            LocalDate.parse(marker.dayIso)
        } catch (_: Exception) {
            return@mapNotNull null
        }
        val matchedPt = points.firstOrNull { pt ->
            val s = pt.day ?: pt.endDay
            val e = pt.endDay ?: pt.day
            s != null && e != null && !day.isBefore(s) && !day.isAfter(e)
        }
        val fraction = matchedPt?.xFraction ?: run {
            if (firstDay == null || lastDay == null || spanDays == null) return@mapNotNull null
            if (day.isBefore(firstDay) || day.isAfter(lastDay)) return@mapNotNull null
            ((day.toEpochDay() - firstDay.toEpochDay()).toDouble() / spanDays).coerceIn(0.0, 1.0)
        }
        if (!fraction.isFinite()) return@mapNotNull null
        ChartMarker(
            fraction = fraction.coerceIn(0.0, 1.0),
            instantS = marker.epochSec,
            label = marker.shortLabel,
            detailText = marker.detailLabel,
            isWarning = marker.isWarning,
        )
    }
}

/** Enriches Health Monitor's `Body Load & MG Overlay` row subtitle with active steady-state compound status. */
internal fun formatHealthMonitorPkSubtitle(snapshot: PkMultiWeekStepMarkersSnapshot?): String {
    val fallback = "30d–90d GLP-1 & stack accumulation vs RHR/HRV"
    if (snapshot == null) return fallback
    val latestRegimen = snapshot.activeRegimenSummaryByDayIso.entries
        .maxByOrNull { it.key }
        ?.value
        ?.takeIf { it.isNotBlank() }
    val latestMarker = snapshot.markers.lastOrNull()
    return when {
        latestRegimen != null && latestMarker != null ->
            "$latestRegimen · ${latestMarker.shortLabel} (${formatDayShort(latestMarker.dayIso)})"
        latestRegimen != null -> "$latestRegimen · 30d–90d overlay"
        latestMarker != null -> "${latestMarker.detailLabel} · ${formatDayShort(latestMarker.dayIso)}"
        else -> fallback
    }
}

/** Enriches a scrubbed day readout's `contextLabel` with active regimen & day context tags when PK is ON. */
internal fun enrichMetricReadoutWithPkContext(
    base: ScrubReadout,
    dayIso: String?,
    pkSnapshot: PkMultiWeekStepMarkersSnapshot?,
): ScrubReadout {
    if (dayIso == null || pkSnapshot == null) return base
    val regimen = pkSnapshot.activeRegimenSummaryByDayIso[dayIso]?.takeIf { it.isNotBlank() }
    val tags = pkSnapshot.dayContextTagsByIso[dayIso].orEmpty()
    if (regimen == null && tags.isEmpty()) return base
    val suffix = buildList {
        if (regimen != null) add(regimen)
        tags.sorted().take(2).forEach { add(PkDayContextTag.displayLabel(it)) }
    }.joinToString(" · ")
    val mergedContext = if (base.contextLabel.isBlank()) suffix else "${base.contextLabel} · $suffix"
    return base.copy(contextLabel = mergedContext)
}

/** Parses `MainActivity` demo intent extra `"goose_demo_pk_scenario"` (`"A"`, `"B"`, `"C"`, `"D"`, `"ALL"`). */
internal fun parseDemoPkScenarioCode(code: String?): DemoPkScenario? = when (code?.trim()?.uppercase()) {
    "A", "CAFFEINE", "CAFFEINE_DEEP_SLEEP" -> DemoPkScenario.CAFFEINE_DEEP_SLEEP
    "B", "ALCOHOL", "ALCOHOL_LATE_DINNER" -> DemoPkScenario.ALCOHOL_LATE_DINNER
    "C", "TIRZEPATIDE", "TIRZEPATIDE_TITRATION" -> DemoPkScenario.TIRZEPATIDE_TITRATION
    "D", "THEANINE", "NULL", "NULL_L_THEANINE" -> DemoPkScenario.NULL_L_THEANINE
    "ALL" -> DemoPkScenario.ALL
    else -> null
}

/** Strictly `BuildConfig.ENABLE_DEMO`-gated off-Main scenario seeder invoked from `MainActivity`. */
internal suspend fun seedDemoPkScenarioOffMain(context: Context, rawCode: String?) {
    if (!BuildConfig.ENABLE_DEMO) return
    val scenario = parseDemoPkScenarioCode(rawCode) ?: return
    withContext(Dispatchers.IO) {
        try {
            val store = BiohackStoreProvider.get(context.applicationContext)
            DemoPkScenarios.seedIntoStore(
                store = store,
                today = logicalDayNow(),
                scenario = scenario,
                clearExisting = true,
            )
            CoreReaderState.noteDataChanged()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            Unit
        }
    }
}

// =============================================================================
// LEAF COMPOSABLE HOSTS (KEEP EXISTING SCREEN LOCALS SAFELY < 180)
// =============================================================================

/**
 * Unified Sleep & Overnight PK Host for `GooseSleepScreen`:
 * Docks `GoosePkLuminanceStrip` and overnight PK details directly inside `GooseSleepScrubberPanel`
 * sharing ONE `PlotX`, ONE `1dp` Bone crosshair, and ONE synchronized scrub HUD (zero card gap).
 */
@Composable
internal fun SleepHypnogramAndOvernightPkSection(
    selectedDate: LocalDate,
    night: CoreRead.Night?,
    hasHypnogramEpochs: Boolean,
    hrPoints: List<CoreRead.HeartPoint>,
    epochs: CoreSleepEpochs.Night?,
    asleepMinutes: Double?,
    coreRevision: Long,
    initialViewMode: SleepChartViewMode,
    onViewModeChanged: (SleepChartViewMode) -> Unit,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: (epochDay: Long) -> Unit,
) {
    val context = LocalContext.current
    val zone = remember { ZoneId.systemDefault() }
    var pkSnapshot by remember(selectedDate, night?.startTs, night?.endTs) {
        mutableStateOf<PkPreSleepContextSnapshot?>(null)
    }

    LaunchedEffect(selectedDate, night?.startTs, night?.endTs, coreRevision) {
        if (night == null) {
            pkSnapshot = null
            return@LaunchedEffect
        }
        pkSnapshot = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                PkSnapshotLoader.create(context).loadPreSleepContext(
                    nightStartEpochSec = night.startTs,
                    nightEndEpochSec = night.endTs,
                    day = selectedDate,
                    zone = zone,
                )
            }.getOrNull()
        }
    }

    Column {
        Spacer(Modifier.height(22.dp))
        if (night != null && hasHypnogramEpochs) {
            GooseSleepScrubberPanel(
                night = night,
                hrPoints = hrPoints,
                epochs = epochs,
                asleepMinutes = asleepMinutes,
                coreRevision = coreRevision,
                zone = zone,
                initialViewMode = initialViewMode,
                onViewModeChanged = onViewModeChanged,
                overnightPkSnapshot = pkSnapshot,
                onOpenDoseDetail = onOpenDoseDetail,
                onOpenBodyLoadPk = onOpenBodyLoadPk,
            )
        } else {
            GooseGridRule()
            val pk = pkSnapshot
            if (pk != null) {
                Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                    GooseSleepDockedPkDetails(
                        snapshot = pk,
                        zone = zone,
                        onOpenDoseDetail = onOpenDoseDetail,
                        onOpenBodyLoadPk = { onOpenBodyLoadPk(pk.priorEveningDay.toEpochDay()) },
                    )
                }
            }
        }
    }
}

internal data class WorkoutPkLoadResult(
    val snapshot: PkActiveWindowSnapshot? = null,
    val doseTickEpochs: List<Long> = emptyList(),
)

/** Off-Main loader for `GooseWorkoutDetailScreen` active PK context + `[start - 1h, end]` dose ticks. */
internal suspend fun loadWorkoutPkContextOffMain(
    context: Context,
    workoutStartTs: Long,
    workoutEndTs: Long,
    workoutDate: LocalDate,
    zone: ZoneId,
): WorkoutPkLoadResult = withContext(Dispatchers.IO) {
    val activeSnap = runCatchingCancellable {
        PkSnapshotLoader.create(context).loadActiveAtWindow(
            startEpochSec = workoutStartTs,
            endEpochSec = workoutEndTs,
            day = workoutDate,
            zone = zone,
        )
    }.getOrNull()
    val ticks = runCatchingCancellable {
        val store = BiohackStoreProvider.get(context)
        store.dosesForWindow(workoutStartTs - 3_600L, workoutEndTs)
            .map { it.takenAtEpochSec }
            .distinct()
            .sorted()
    }.getOrDefault(emptyList())
    WorkoutPkLoadResult(snapshot = activeSnap, doseTickEpochs = ticks)
}

/** Leaf host loading today's PK activities + workout overlap badges for `GooseStrainDetailScreen`. */
@Composable
internal fun StrainPkActivitiesHost(
    selectedDate: LocalDate,
    dayWorkouts: List<WorkoutRow>,
    coreRevision: Long,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: (epochDay: Long) -> Unit,
) {
    val context = LocalContext.current
    val zone = remember { ZoneId.systemDefault() }
    var rows by remember(selectedDate) { mutableStateOf<List<GoosePkActivityRowModel>>(emptyList()) }

    LaunchedEffect(selectedDate, dayWorkouts, coreRevision) {
        rows = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val snap = PkSnapshotLoader.create(context).load24hSnapshot(selectedDate, zone)
                val overlaps = computeWorkoutOverlapBadges(snap, dayWorkouts)
                buildPkActivityRowModelsFromSnapshot(
                    snapshot = snap,
                    zone = zone,
                    overlapBadgesByDoseId = overlaps,
                )
            }.getOrDefault(emptyList())
        }
    }

    GooseStrainPkSection(
        rows = rows,
        epochDay = selectedDate.toEpochDay(),
        onOpenDoseDetail = onOpenDoseDetail,
        onOpenBodyLoadPk = { onOpenBodyLoadPk(selectedDate.toEpochDay()) },
    )
}

/**
 * Leaf host for `GooseRecoveryDetailScreen` (`LAST NIGHT'S ACTIVE LOAD · POP. EST.`).
 * Strictly anchored to last night's `mainNight.startTs` (or prior-evening 23:00 fallback).
 */
@Composable
internal fun RecoveryLastNightPkHost(
    selectedDate: LocalDate,
    coreRevision: Long,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: (epochDay: Long) -> Unit,
) {
    val context = LocalContext.current
    val zone = remember { ZoneId.systemDefault() }
    var pkSnapshot by remember(selectedDate) { mutableStateOf<PkPreSleepContextSnapshot?>(null) }

    LaunchedEffect(selectedDate, coreRevision) {
        pkSnapshot = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                CoreRead.open(context)
                val (_, dayEndSec) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
                val nightFrom = selectedDate.minusDays(1).atTime(15, 0).atZone(zone).toEpochSecond()
                val mainNight = CoreRead.nights(nightFrom, dayEndSec).maxByOrNull { it.endTs - it.startTs }
                val startTs = mainNight?.startTs ?: selectedDate.minusDays(1).atTime(23, 0).atZone(zone).toEpochSecond()
                val endTs = mainNight?.endTs ?: selectedDate.atTime(7, 0).atZone(zone).toEpochSecond()
                PkSnapshotLoader.create(context).loadPreSleepContext(
                    nightStartEpochSec = startTs,
                    nightEndEpochSec = endTs,
                    day = selectedDate,
                    zone = zone,
                )
            }.getOrNull()
        }
    }

    val pk = pkSnapshot ?: return
    Spacer(Modifier.height(12.dp))
    GooseRecoveryLastNightPkPanel(
        snapshot = pk,
        zone = zone,
        onOpenDoseDetail = onOpenDoseDetail,
        onOpenPriorEveningPk = { onOpenBodyLoadPk(pk.priorEveningDay.toEpochDay()) },
    )
}

/** Leaf host enriching Health Monitor's `Body Load & MG Overlay` row with active steady-state status. */
@Composable
internal fun HealthMonitorPkOverlayRow(
    selectedDate: LocalDate,
    coreRevision: Long,
    onOpenBodyLoadPkOverlay: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val zone = remember { ZoneId.systemDefault() }
    var subtitle by remember(selectedDate) {
        mutableStateOf(formatHealthMonitorPkSubtitle(null))
    }

    LaunchedEffect(selectedDate, coreRevision) {
        subtitle = withContext(Dispatchers.IO) {
            val snap = runCatchingCancellable {
                PkSnapshotLoader.create(context).loadMultiWeekStepMarkers(
                    windowDays = 30,
                    endDay = selectedDate,
                    zone = zone,
                )
            }.getOrNull()
            formatHealthMonitorPkSubtitle(snap)
        }
    }

    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
        GooseHairlineRow(
            icon = Icons.Rounded.Biotech,
            iconTint = tokens.signalLabActive,
            title = "Body Load & MG Overlay",
            subtitle = subtitle,
            trailingText = "OVERLAY",
            trailingColor = tokens.contentTertiary,
            onClick = onOpenBodyLoadPkOverlay,
        )
        GooseHairlineDivider(color = tokens.borderHairline)
    }
}
