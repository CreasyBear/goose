package com.noop.ui.biohack

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.BuildConfig
import com.noop.biohack.BiohackMutationSignal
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
import com.noop.core.runCatchingCancellable
import com.noop.data.WorkoutRow
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.goose.ChartMarker
import com.noop.ui.goose.ChartPoint
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.goose.ScrubReadout
import com.noop.ui.logicalDayNow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface TodayChronologicalActivity {
    val sortEpochSec: Long
    val stableKey: String
    val contentType: String

    data class Workout(val workout: WorkoutRow) : TodayChronologicalActivity {
        override val sortEpochSec: Long get() = workout.startTs
        override val stableKey: String get() = "workout_${workout.deviceId}_${workout.source}_${workout.sport}_${workout.startTs}_${workout.endTs}"
        override val contentType: String get() = "activity_row"
    }

    data class Dose(val dose: GoosePkActivityRowModel) : TodayChronologicalActivity {
        override val sortEpochSec: Long get() = dose.takenAtEpochSec
        override val stableKey: String get() = "pk_dose_${dose.doseId}"
        override val contentType: String get() = "pk_activity_row"
    }
}

internal fun interleaveTodayActivities(workouts: List<WorkoutRow>, doses: List<GoosePkActivityRowModel>): List<TodayChronologicalActivity> =
    buildList(workouts.size + doses.size) {
        workouts.forEach { add(TodayChronologicalActivity.Workout(it)) }
        doses.forEach { add(TodayChronologicalActivity.Dose(it)) }
    }.sortedByDescending { it.sortEpochSec }

internal fun formatActiveCarryoverSummary(snapshot: Pk24hSnapshot, nowEpochSec: Long): String? {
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
                    val range = formatRangeForUnit(pt.centralLowCanonical ?: pt.centralCanonical, pt.centralCanonical, hi, curve.displayUnit, curve.isRibbonCollapsed)
                    if ((spec?.halfLifeHours ?: 0.0) > 24.0) {
                        val lastDose = snapshot.lookbackDoses.filter { resolveCanonicalPkCompoundId(it.compoundId, snapshot.allCompounds) == cid }.maxByOrNull { it.takenAtEpochSec }
                        val dayNum = lastDose?.let { ((nowEpochSec - it.takenAtEpochSec).coerceAtLeast(0L) / 86_400L).toInt() }
                        val dayTag = dayNum?.let { " Day $it ·" }.orEmpty()
                        parts.add("$name$dayTag $range est.")
                    } else parts.add("$name $range now")
                }
            }
            is PkCurveResult.EthanolBacCurve -> {
                val pt = curve.points.minByOrNull { abs(it.epochSec - nowEpochSec) } ?: continue
                val hi = pt.mmHighGdL ?: pt.michaelisMentenGdL
                if (hi >= 0.005) parts.add("$name ${formatBacRange2Dec(pt.mmLowGdL ?: pt.michaelisMentenGdL, pt.michaelisMentenGdL, hi)} now")
            }
            else -> Unit
        }
        if (parts.size >= 2) break
    }
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}

internal fun computeWorkoutOverlapBadges(snapshot: Pk24hSnapshot, workouts: List<WorkoutRow>): Map<String, String> {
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
                    curve.points.any { pt -> pt.epochSec in w.startTs..w.endTs && (pt.centralHighCanonical ?: pt.centralCanonical) >= thresh }
                }
                is PkCurveResult.EthanolBacCurve -> curve.points.any { pt -> pt.epochSec in w.startTs..w.endTs && (pt.mmHighGdL ?: pt.michaelisMentenGdL) >= 0.005 }
                is PkCurveResult.PhaseEnvelopeCurve -> curve.points.any { pt -> pt.epochSec in w.startTs..w.endTs && (pt.centralHighCanonical ?: pt.centralCanonical) >= 0.15 }
                else -> false
            }
        }
        if (activeDuringAny) out[dose.id] = "Overlaps workout"
    }
    return out
}

internal fun formatActivePkSummaryAtEpoch(snapshot: Pk24hSnapshot?, epochSec: Long): String? {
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
                    val range = formatRangeForUnit(pt.centralLowCanonical ?: pt.centralCanonical, pt.centralCanonical, hi, curve.displayUnit, curve.isRibbonCollapsed)
                    parts.add("$name ${if (curve.isRibbonCollapsed) range else "$range est."}")
                }
            }
            is PkCurveResult.EthanolBacCurve -> {
                val pt = curve.points.minByOrNull { abs(it.epochSec - epochSec) } ?: continue
                val hi = pt.mmHighGdL ?: pt.michaelisMentenGdL
                if (hi >= 0.005) parts.add("$name ${formatBacRange2Dec(pt.mmLowGdL ?: pt.michaelisMentenGdL, pt.michaelisMentenGdL, hi)}")
            }
            else -> Unit
        }
        if (parts.size >= 2) break
    }
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}

private val PK_MARKER_ELIGIBLE_METRICS: Set<GooseMetricKey> = setOf(
    GooseMetricKey.RestingHr, GooseMetricKey.Hrv, GooseMetricKey.Charge,
    GooseMetricKey.SleepMinutes, GooseMetricKey.DeepMinutes, GooseMetricKey.RemMinutes, GooseMetricKey.RespRate,
)
private val PK_MARKER_ELIGIBLE_RANGES: Set<GooseChartRange> = setOf(GooseChartRange.D14, GooseChartRange.D30, GooseChartRange.D90)

internal fun isMetricPkMarkerEligible(metric: GooseMetricKey, range: GooseChartRange): Boolean =
    metric in PK_MARKER_ELIGIBLE_METRICS && range in PK_MARKER_ELIGIBLE_RANGES

internal fun mapPkStepMarkersToChartMarkers(stepMarkers: List<PkStepMarker>, points: List<ChartPoint>): List<ChartMarker> =
    com.noop.ui.designsystem.mapStepMarkersToChartMarkers(stepMarkers, points)

internal fun formatHealthMonitorPkSubtitle(snapshot: PkMultiWeekStepMarkersSnapshot?): String {
    val fallback = "30–90 days · resting HR and HRV"
    if (snapshot == null) return fallback
    val latestRegimen = snapshot.activeRegimenSummaryByDayIso.entries.maxByOrNull { it.key }?.value?.takeIf { it.isNotBlank() }
    val latestMarker = snapshot.markers.lastOrNull()
    return when {
        latestRegimen != null && latestMarker != null -> "$latestRegimen · ${latestMarker.shortLabel} (${formatDayShort(latestMarker.dayIso)})"
        latestRegimen != null -> "$latestRegimen · 30d–90d overlay"
        latestMarker != null -> "${latestMarker.detailLabel} · ${formatDayShort(latestMarker.dayIso)}"
        else -> fallback
    }
}

internal fun enrichMetricReadoutWithPkContext(base: ScrubReadout, dayIso: String?, pkSnapshot: PkMultiWeekStepMarkersSnapshot?): ScrubReadout {
    if (dayIso == null || pkSnapshot == null) return base
    val regimen = pkSnapshot.activeRegimenSummaryByDayIso[dayIso]?.takeIf { it.isNotBlank() }
    val tags = pkSnapshot.dayContextTagsByIso[dayIso].orEmpty()
    if (regimen == null && tags.isEmpty()) return base
    val suffix = buildList {
        if (regimen != null) add(regimen)
        tags.sorted().take(2).forEach { add(PkDayContextTag.displayLabel(it)) }
    }.joinToString(" · ")
    return base.copy(contextLabel = if (base.contextLabel.isBlank()) suffix else "${base.contextLabel} · $suffix")
}

internal fun parseDemoPkScenarioCode(code: String?): DemoPkScenario? = when (code?.trim()?.uppercase()) {
    "A", "CAFFEINE", "CAFFEINE_DEEP_SLEEP" -> DemoPkScenario.CAFFEINE_DEEP_SLEEP
    "B", "ALCOHOL", "ALCOHOL_LATE_DINNER" -> DemoPkScenario.ALCOHOL_LATE_DINNER
    "C", "TIRZEPATIDE", "TIRZEPATIDE_TITRATION" -> DemoPkScenario.TIRZEPATIDE_TITRATION
    "D", "THEANINE", "NULL", "NULL_L_THEANINE" -> DemoPkScenario.NULL_L_THEANINE
    "ALL" -> DemoPkScenario.ALL
    else -> null
}

internal suspend fun seedDemoPkScenarioOffMain(context: Context, rawCode: String?) {
    if (!BuildConfig.ENABLE_DEMO) return
    val scenario = parseDemoPkScenarioCode(rawCode) ?: return
    withContext(Dispatchers.IO) {
        try {
            DemoPkScenarios.seedIntoStore(BiohackStoreProvider.get(context.applicationContext), logicalDayNow(), scenario, clearExisting = true)
            CoreReaderState.noteDataChanged()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            Unit
        }
    }
}

internal data class WorkoutPkLoadResult(
    val snapshot: PkActiveWindowSnapshot? = null,
    val doseTickEpochs: List<Long> = emptyList(),
)

internal suspend fun loadWorkoutPkContextOffMain(
    context: Context, workoutStartTs: Long, workoutEndTs: Long, workoutDate: LocalDate, zone: ZoneId,
): WorkoutPkLoadResult = withContext(Dispatchers.IO) {
    val activeSnap = runCatchingCancellable { PkSnapshotLoader.create(context).loadActiveAtWindow(workoutStartTs, workoutEndTs, workoutDate, zone) }.getOrNull()
    val ticks = runCatchingCancellable { BiohackStoreProvider.get(context).dosesForWindow(workoutStartTs - 3_600L, workoutEndTs).map { it.takenAtEpochSec }.distinct().sorted() }.getOrDefault(emptyList())
    WorkoutPkLoadResult(snapshot = activeSnap, doseTickEpochs = ticks)
}

@Composable
internal fun StrainPkActivitiesHost(
    selectedDate: LocalDate,
    dayWorkouts: List<WorkoutRow>,
    coreRevision: Long,
    zone: ZoneId,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: (epochDay: Long) -> Unit,
) {
    val context = LocalContext.current
    val doseRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    var rows by remember(selectedDate, zone) { mutableStateOf<List<GoosePkActivityRowModel>>(emptyList()) }
    var carryover by remember(selectedDate, zone) { mutableStateOf<String?>(null) }

    LaunchedEffect(selectedDate, dayWorkouts, coreRevision, doseRevision, zone) {
        val loaded = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val snap = PkSnapshotLoader.create(context).load24hSnapshot(selectedDate, zone)
                val overlaps = computeWorkoutOverlapBadges(snap, dayWorkouts)
                buildPkActivityRowModelsFromSnapshot(snap, zone = zone, overlapBadgesByDoseId = overlaps) to
                    formatActiveCarryoverSummary(snap, nowEpochSec = minOf(Instant.now().epochSecond, snap.windowEndEpochSec))
            }.getOrDefault(emptyList<GoosePkActivityRowModel>() to null)
        }
        rows = loaded.first
        carryover = loaded.second
    }

    StrainSubstancesBlock(rows, selectedDate.toEpochDay(), onOpenDoseDetail, { onOpenBodyLoadPk(selectedDate.toEpochDay()) }, carryover = carryover)
}

@Composable
internal fun RecoveryLastNightPkHost(
    selectedDate: LocalDate,
    coreRevision: Long,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: (epochDay: Long) -> Unit,
) {
    val context = LocalContext.current
    val zone = remember { ZoneId.systemDefault() }
    val doseRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    var pkSnapshot by remember(selectedDate) { mutableStateOf<PkPreSleepContextSnapshot?>(null) }

    LaunchedEffect(selectedDate, coreRevision, doseRevision) {
        pkSnapshot = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                CoreRead.open(context)
                val (_, dayEndSec) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
                val nightFrom = selectedDate.minusDays(1).atTime(15, 0).atZone(zone).toEpochSecond()
                val mainNight = CoreRead.nights(nightFrom, dayEndSec).maxByOrNull { it.endTs - it.startTs }
                val startTs = mainNight?.startTs ?: selectedDate.minusDays(1).atTime(23, 0).atZone(zone).toEpochSecond()
                val endTs = mainNight?.endTs ?: selectedDate.atTime(7, 0).atZone(zone).toEpochSecond()
                PkSnapshotLoader.create(context).loadPreSleepContext(startTs, endTs, selectedDate, zone)
            }.getOrNull()
        }
    }

    val pk = pkSnapshot ?: return
    RecoveryLastNightBlock(pk, zone, onOpenDoseDetail, { onOpenBodyLoadPk(pk.priorEveningDay.toEpochDay()) })
}

@Composable
internal fun HealthMonitorSubstancesHost(
    selectedDate: LocalDate,
    coreRevision: Long,
    onOpenBodyLoadPkOverlay: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val zone = remember { ZoneId.systemDefault() }
    val doseRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    var subtitle by remember(selectedDate) { mutableStateOf<String?>(null) }
    LaunchedEffect(selectedDate, coreRevision, doseRevision) {
        subtitle = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val store = BiohackStoreProvider.get(context)
                val end = selectedDate.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1
                if (store.dosesForWindow(0L, end).isEmpty()) return@runCatchingCancellable null
                formatHealthMonitorPkSubtitle(PkSnapshotLoader.create(context).loadMultiWeekStepMarkers(windowDays = 30, endDay = selectedDate, zone = zone))
            }.getOrElse { "30d–90d stack accumulation" }
        }
    }
    val rowSubtitle = subtitle ?: return
    Column(modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
        GooseRecordRow(
            title = "Doses & 30–90d overlay",
            subtitle = rowSubtitle,
            leadingDotColor = tokens.signalLabActive,
            trailingText = "Overlay",
            trailingColor = tokens.contentTertiary,
            onClick = onOpenBodyLoadPkOverlay,
        )
    }
}
