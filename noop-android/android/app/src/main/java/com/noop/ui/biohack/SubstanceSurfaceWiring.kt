package com.noop.ui.biohack

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.domain.GooseSessionClocks
import com.noop.domain.ChartMarker
import com.noop.domain.ChartPoint

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkActiveWindowSnapshot
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkStepMarker
import com.noop.biohack.pk.PkCurveResult
import com.noop.core.runCatchingCancellable
import com.noop.data.JournalStore
import com.noop.data.WorkoutRow
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.JournalPresenter
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/** What earlier doses still leave on board: now on the present day, at the day's end when [nowEpochSec] is null. */
internal fun formatActiveCarryoverSummary(snapshot: Pk24hSnapshot, nowEpochSec: Long?): String? {
    if (snapshot.todayDoses.isNotEmpty()) return null
    val atEpochSec = nowEpochSec ?: snapshot.windowEndEpochSec
    val word = if (nowEpochSec != null) "now" else "est."
    val specsById = snapshot.allCompounds.associateBy { it.id }
    val parts = mutableListOf<String>()
    for ((cid, curve) in snapshot.curvesByCompoundId) {
        val spec = specsById[cid]
        val name = formatConsumerCompoundName(cid, spec?.name ?: cid)
        when (curve) {
            is PkCurveResult.SystemicMassCurve -> {
                val pt = curve.points.minByOrNull { abs(it.epochSec - atEpochSec) } ?: continue
                val hi = pt.centralHighCanonical ?: pt.centralCanonical
                val thresh = (spec?.clearanceThresholdCanonical ?: 1.0).coerceAtLeast(0.05)
                if (hi >= thresh) {
                    val range = formatRangeForUnit(pt.centralLowCanonical ?: pt.centralCanonical, pt.centralCanonical, hi, curve.displayUnit, curve.isRibbonCollapsed)
                    if ((spec?.halfLifeHours ?: 0.0) > 24.0) {
                        val lastDose = snapshot.lookbackDoses.filter { resolveCanonicalPkCompoundId(it.compoundId, snapshot.allCompounds) == cid }.maxByOrNull { it.takenAtEpochSec }
                        val dayNum = lastDose?.let { ((atEpochSec - it.takenAtEpochSec).coerceAtLeast(0L) / 86_400L).toInt() }
                        val dayTag = dayNum?.let { " Day $it ·" }.orEmpty()
                        parts.add("$name$dayTag $range est.")
                    } else parts.add("$name $range $word")
                }
            }
            is PkCurveResult.EthanolBacCurve -> {
                val pt = curve.points.minByOrNull { abs(it.epochSec - atEpochSec) } ?: continue
                val hi = pt.mmHighGdL ?: pt.michaelisMentenGdL
                if (hi >= 0.005) parts.add("$name ${formatBacRange2Dec(pt.mmLowGdL ?: pt.michaelisMentenGdL, pt.michaelisMentenGdL, hi)} $word")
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

internal fun mapPkStepMarkersToChartMarkers(stepMarkers: List<PkStepMarker>, points: List<ChartPoint>): List<ChartMarker> =
    com.noop.domain.mapPkStepMarkersToChartMarkers(stepMarkers, points)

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

internal data class WorkoutPkLoadResult(
    val snapshot: PkActiveWindowSnapshot? = null,
    val doseTickEpochs: List<Long> = emptyList(),
)

internal suspend fun loadWorkoutPkContextOffMain(
    context: Context, workoutStartTs: Long, workoutEndTs: Long, workoutDate: LocalDate, zone: ZoneId,
): WorkoutPkLoadResult {
    val (activeSnap, ticks) = JournalStore.loadStrainPkActivities(context, workoutStartTs, workoutEndTs, workoutDate, zone)
    return WorkoutPkLoadResult(snapshot = activeSnap, doseTickEpochs = ticks)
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
        val loaded = runCatchingCancellable {
            val snap = JournalStore.loadDosesDay(
                context = context,
                day = selectedDate,
                zone = zone,
                sample = JournalPresenter.sampleSourceOrNull(context, selectedDate, zone),
            ).snapshot24h
            val overlaps = computeWorkoutOverlapBadges(snap, dayWorkouts)
            buildPkActivityRowModelsFromSnapshot(snap, zone = zone, overlapBadgesByDoseId = overlaps) to
                formatActiveCarryoverSummary(snap, nowEpochSec = minOf(GooseSessionClocks.current().nowSec(), snap.windowEndEpochSec))
        }.getOrDefault(emptyList<GoosePkActivityRowModel>() to null)
        rows = loaded.first
        carryover = loaded.second
    }

    StrainSubstancesBlock(rows, selectedDate.toEpochDay(), onOpenDoseDetail, { onOpenBodyLoadPk(selectedDate.toEpochDay()) }, carryover = carryover)
}

@Composable
internal fun HealthMonitorSubstancesHost(
    selectedDate: LocalDate,
    coreRevision: Long,
    onOpenBodyLoadPkOverlay: () -> Unit,
) {
    val context = LocalContext.current
    val colors = GooseTheme.colors
    val zone = GooseSessionClocks.current().zone
    val doseRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    var subtitle by remember(selectedDate) { mutableStateOf<String?>(null) }
    LaunchedEffect(selectedDate, coreRevision, doseRevision) {
        subtitle = runCatchingCancellable {
            JournalStore.loadHealthMonitorStepMarkers(context, selectedDate, zone)?.let(::formatHealthMonitorPkSubtitle)
        }.getOrElse { "30d–90d stack accumulation" }
    }
    val rowSubtitle = subtitle ?: return
    Column(modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
        GooseCoreNavRow(
            title = "Doses & 30–90d overlay",
            subtitle = rowSubtitle,
            leadingDotColor = colors.coreMark,
            valueText = "Overlay",
            chevron = true,
            onClick = onOpenBodyLoadPkOverlay,
        )
    }
}
