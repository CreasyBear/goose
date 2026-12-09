package com.noop.ui.strain

import com.noop.location.RoutePoint
import kotlin.math.abs
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.noop.biohack.CardiacDriftSeverity
import com.noop.analytics.RouteMath
import com.noop.biohack.SailingSessionReport
import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingReports
import com.noop.core.CoreTrainingSession
import com.noop.ui.UnitFormatter
import com.noop.prefs.UnitSystem
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSparkline
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

internal fun workoutZoneBpmEdges(zoneModel: GooseWorkoutHrMath.ZoneModel): List<Double>? {
    if (!zoneModel.isHrr) return null
    val bands = GooseWorkoutHrMath.zoneBands(zoneModel)
    if (bands.size != 5) return null
    val edges = listOf(
        bands[0].lowBpm,
        bands[1].lowBpm,
        bands[2].lowBpm,
        bands[3].lowBpm,
        bands[4].lowBpm,
        zoneModel.maxHr,
    )
    for (i in 0 until edges.lastIndex) {
        if (!edges[i].isFinite() || !edges[i + 1].isFinite() || edges[i + 1] <= edges[i]) return null
    }
    return edges
}

internal data class TimedRoutePoint(
    val lat: Double,
    val lon: Double,
    val tsSec: Long,
)

internal fun resolveRouteTrackPoints(
    routePoints: List<RoutePoint>?,
    routePolyline: String?,
    startTs: Long,
    endTs: Long,
): List<TimedRoutePoint> {
    if (!routePoints.isNullOrEmpty() && routePoints.size >= 2) {
        return routePoints.map { TimedRoutePoint(it.lat, it.lon, it.tMs / 1000L) }
    }
    val decoded = routePolyline?.takeIf { it.isNotBlank() }?.let {
        runCatching { RouteMath.decode(it) }.getOrNull()
    }.orEmpty()
    if (decoded.size < 2) return emptyList()
    val dur = (endTs - startTs).coerceAtLeast(1L).toDouble()
    val denom = (decoded.size - 1).coerceAtLeast(1).toDouble()
    return decoded.mapIndexed { idx, p ->
        val ts = startTs + ((idx.toDouble() / denom) * dur).roundToInt().toLong()
        TimedRoutePoint(p.lat, p.lon, ts)
    }
}

internal data class RouteScrubSnapshot(
    val activeIndex: Int?,
    val elapsedSec: Long?,
    val paceSecPerKm: Double?,
    val totalDistanceM: Double,
)

internal fun resolveRouteScrubState(
    points: List<TimedRoutePoint>,
    scrubTsSec: Long?,
    workoutStartTs: Long,
    durationS: Double,
    recordedDistanceM: Double?,
): RouteScrubSnapshot {
    val latLngs = points.map { RouteMath.LatLng(it.lat, it.lon) }
    val computedDist = RouteMath.totalMeters(latLngs)
    val totalDist = recordedDistanceM?.takeIf { it.isFinite() && it > 0.0 } ?: computedDist
    val avgPace = RouteMath.paceSecPerKm(totalDist, durationS.coerceAtLeast(1.0))

    if (scrubTsSec == null || points.size < 2) {
        return RouteScrubSnapshot(null, null, avgPace, totalDist)
    }
    var bestIdx = 0
    var bestDiff = abs(points[0].tsSec - scrubTsSec)
    for (i in 1 until points.size) {
        val diff = abs(points[i].tsSec - scrubTsSec)
        if (diff < bestDiff) {
            bestDiff = diff
            bestIdx = i
        }
    }
    val lo = (bestIdx - 3).coerceAtLeast(0)
    val hi = (bestIdx + 3).coerceAtMost(points.lastIndex)
    val segDt = (points[hi].tsSec - points[lo].tsSec).toDouble()
    val segDist = if (hi > lo) RouteMath.totalMeters(latLngs.subList(lo, hi + 1)) else 0.0
    val localPace = if (segDt > 0.0 && segDist >= 10.0) {
        RouteMath.paceSecPerKm(segDist, segDt)
    } else {
        avgPace
    }
    return RouteScrubSnapshot(
        activeIndex = bestIdx,
        elapsedSec = (points[bestIdx].tsSec - workoutStartTs).coerceAtLeast(0L),
        paceSecPerKm = localPace,
        totalDistanceM = totalDist,
    )
}

internal data class StrengthLedgerEntry(
    val title: String,
    val workingSets: Int,
    val topSetKg: Double?,
    val bestE1rmKg: Double?,
    val isSuperset: Boolean,
)

internal data class StrengthLedgerSummary(
    val tonnageKg: Double,
    val densityKgPerMin: Double?,
    val loadAu: Double?,
    val rows: List<StrengthLedgerEntry>,
)

internal fun buildStrengthLedgerSummary(detail: CoreTrainingSession.Output): StrengthLedgerSummary {
    val s = detail.summary
    val tonnage = ((s?.volumeKg ?: 0.0) + (s?.bodyweightVolumeKg ?: 0.0)).coerceAtLeast(0.0)
    val rows = detail.groups.flatMap { group ->
        val isSuperset = group.size > 1
        group.map { ex ->
            val bestE1rm = ex.sets
                .filter { it.isWorking }
                .mapNotNull { it.e1rmKg?.takeIf { v -> v.isFinite() && v > 0.0 } }
                .maxOrNull()
                ?: ex.sets.mapNotNull { it.e1rmKg?.takeIf { v -> v.isFinite() && v > 0.0 } }.maxOrNull()
            StrengthLedgerEntry(
                title = ex.title,
                workingSets = ex.workingSets,
                topSetKg = ex.topSetKg?.takeIf { it.isFinite() && it > 0.0 },
                bestE1rmKg = bestE1rm,
                isSuperset = isSuperset,
            )
        }
    }
    return StrengthLedgerSummary(
        tonnageKg = tonnage,
        densityKgPerMin = s?.densityKgPerMinute?.takeIf { it.isFinite() && it > 0.0 },
        loadAu = detail.rating?.loadAU?.takeIf { it.isFinite() && it > 0.0 },
        rows = rows,
    )
}

private fun formatTonnageHeader(kg: Double): String {
    if (!kg.isFinite() || kg <= 0.0) return "—"
    return if (kg >= 1000.0) String.format(Locale.US, "%,.0f kg", kg) else "${kg.roundToInt()} kg"
}

/** A strength session's sets: the session totals, each exercise with its sets and trend, and the muscles it worked. */
@Composable
internal fun StrengthLedger(
    detail: CoreTrainingSession.Output,
    strengthReport: CoreTrainingReports.Strength? = null,
    snapshot: CoreTraining.Snapshot? = null,
    zone: ZoneId = ZoneId.systemDefault(),
    onOpenExerciseProgression: ((exerciseId: String?) -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val model = remember(detail, strengthReport, snapshot, zone) {
        StrengthSessionHighlightResolver.compute(
            detail = detail,
            strengthReport = strengthReport,
            snapshot = snapshot,
            nowEpochSec = detail.endTs,
            zone = zone,
        )
    }
    if (model.rows.isEmpty()) return
    GooseSection(title = "Strength sets", trailingDoor = model.loadAu?.let { "Session load ${it.roundToInt()}" }) {
        model.prBannerHeadline?.let { GooseStatusStrip(title = it, dotColor = tokens.signalRecoveryHigh, detailMaxLines = 2) }
        GooseStatStrip(
            listOf(
                GooseStatCell("Sets", "${model.workingSets}", if (model.unpricedBodyweightSets > 0) "${model.unpricedBodyweightSets} bodyweight" else "Working"),
                GooseStatCell("Volume", formatTonnageHeader(model.tonnageKg), "Weight × reps"),
                GooseStatCell("Density", model.densityKgPerMin?.let { "${it.roundToInt()} kg/min" } ?: "—", "Pace"),
            ),
        )
        model.rows.forEachIndexed { i, row ->
            val accent = if (row.primaryPrBadge != null) tokens.signalRecoveryHigh else tokens.signalStrain
            GooseRecordRow(
                title = if (row.isSuperset) "Superset · ${row.title}" else row.title,
                subtitle = listOfNotNull(
                    row.primaryPrBadge, row.muscleSubtitle,
                    row.transcriptSegments.joinToString(" · ") { it.text }.ifBlank { "${row.workingSets} working sets" },
                    row.vsPreviousText,
                ).joinToString(" · "),
                subtitleMaxLines = 3,
                subtitleColor = tokens.signalRecoveryHigh.takeIf { row.primaryPrBadge != null },
                trailingText = row.headlineValueText,
                trailingContent = if (row.sparklineValues.size >= 2) ({ GooseSparkline(values = row.sparklineValues, accent = accent) }) else null,
                showChevron = onOpenExerciseProgression != null,
                onClick = onOpenExerciseProgression?.let { open -> { open(row.exerciseId) } },
            )
            if (i < model.rows.lastIndex) GooseHairlineDivider()
        }
        if (model.sessionMuscles.isNotEmpty()) {
            Text("Muscles worked", style = GooseType.Overline)
            model.sessionMuscles.take(6).forEach { m ->
                GooseRecordRow(
                    title = m.displayName,
                    subtitle = listOfNotNull("${m.directSets} primary".takeIf { m.directSets > 0 }, "${m.indirectSets} secondary".takeIf { m.indirectSets > 0 }).joinToString(" · "),
                    leadingDotColor = muscleStateColor(m.state, tokens), trailingText = m.state.label, showChevron = false,
                )
            }
        }
    }
}

/**
 * The recorded route in figures: distance and pace, and the elapsed time and pace at the instant the heart-rate
 * chart is scrubbed to.
 */
@Composable
internal fun WorkoutRoute(
    trackPoints: List<TimedRoutePoint>,
    workoutStartTs: Long,
    durationS: Double,
    recordedDistanceM: Double?,
    scrubTimestampSec: Long?,
    unitSystem: UnitSystem = UnitSystem.METRIC,
) {
    if (trackPoints.size < 2) return
    val scrub = remember(trackPoints, scrubTimestampSec, workoutStartTs, durationS, recordedDistanceM) {
        resolveRouteScrubState(trackPoints, scrubTimestampSec, workoutStartTs, durationS, recordedDistanceM)
    }
    val pace = UnitFormatter.paceFromSecPerKm(scrub.paceSecPerKm, unitSystem)
    val distance = UnitFormatter.distanceFromMeters(scrub.totalDistanceM, unitSystem)
    GooseSection(title = "Route", trailingDoor = "${trackPoints.size} points") {
        GooseKeyValueRow(key = "Distance", value = distance, modifier = Modifier.semantics { contentDescription = "Route, $distance, pace $pace" })
        GooseKeyValueRow(
            key = scrub.elapsedSec?.let { "Pace at ${GooseWorkoutHrMath.formatElapsed(it)}" } ?: "Average pace",
            value = pace, showRule = false,
        )
    }
}

/** A sailing session's figures: steady work, tack bursts, cardiac drift and the estimated fluid and sodium lost. */
@Composable
internal fun SailingSession(report: SailingSessionReport) {
    val tokens = GooseTheme.tokens
    val driftColor = when (report.driftSeverity) {
        CardiacDriftSeverity.LOW -> tokens.signalRecoveryHigh
        CardiacDriftSeverity.MODERATE -> tokens.signalRecoveryMid
        CardiacDriftSeverity.HIGH -> tokens.signalWarning
    }
    GooseSection(
        title = "On the water",
        trailingDoor = listOfNotNull(report.distanceNm?.let { String.format(Locale.US, "%.1f nm", it) }, report.driftSeverity.label).joinToString(" · "),
    ) {
        GooseStatStrip(
            listOf(
                GooseStatCell("Zones 1–2", "${report.isometricZ1Z2BasePct.roundToInt()}%", "Hiking and helm"),
                GooseStatCell("Tack bursts", "${report.tackBurstCount}", report.peakBurstHr?.let { "Peak ${it.roundToInt()} bpm" } ?: "None detected"),
            ),
            showBottomRule = false,
        )
        GooseStatStrip(
            listOf(
                GooseStatCell(
                    "Cardiac drift", "${if (report.cardiacDriftPct >= 0.0) "+" else ""}${String.format(Locale.US, "%.1f", report.cardiacDriftPct)}%",
                    "${report.firstWindowBaselineHr.roundToInt()} → ${report.finalWindowBaselineHr.roundToInt()} bpm", driftColor,
                ),
                GooseStatCell("Sodium lost, est.", "${report.estimatedSodiumLossMg.roundToInt()} mg", "${String.format(Locale.US, "%.1f", report.estimatedFluidLossLiters)} L fluid"),
            ),
        )
    }
}
