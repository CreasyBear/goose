package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.noop.analytics.RouteMath
import com.noop.biohack.CardiacDriftSeverity
import com.noop.biohack.SailingSessionReport
import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingReports
import com.noop.core.CoreTrainingSession
import com.noop.location.RoutePoint
import com.noop.prefs.UnitSystem
import com.noop.ui.UnitFormatter
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure 6-element HRR BPM edge array (`[Z1..Z5 lower, maxHr]`) matching `CoreTrainingSession.read` /
 * `HRZones.zones(bpmEdges:)`. Returns null when [zoneModel] is not HRR-backed.
 */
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

internal data class StrengthLedgerRow(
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
    val rows: List<StrengthLedgerRow>,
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
            StrengthLedgerRow(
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

@Composable
internal fun GooseStrengthLedgerPanel(
    detail: CoreTrainingSession.Output,
    strengthReport: CoreTrainingReports.Strength? = null,
    snapshot: CoreTraining.Snapshot? = null,
    zone: ZoneId = ZoneId.systemDefault(),
    onOpenExerciseProgression: ((exerciseId: String?) -> Unit)? = null,
    modifier: Modifier = Modifier,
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

    val headerMeta = buildList {
        add("TONNAGE ${formatTonnageHeader(model.tonnageKg)}")
        model.densityKgPerMin?.let { add("${it.roundToInt()} KG/MIN") }
        model.loadAu?.let { add("${it.roundToInt()} AU") }
    }.joinToString(" · ")

    GooseInstrumentPanel(
        title = "STRENGTH LEDGER",
        trailing = headerMeta,
        trailingColor = if (model.earnedPrs.isNotEmpty()) tokens.signalRecoveryHigh else tokens.signalStrain,
        modifier = modifier,
    ) {
        if (model.prBannerHeadline != null) {
            StrengthEarnedPrBanner(headline = model.prBannerHeadline)
            Spacer(Modifier.height(10.dp))
        }

        StrengthLedgerSummaryStrip(model = model)
        Spacer(Modifier.height(8.dp))

        model.rows.forEachIndexed { idx, row ->
            StrengthExerciseLedgerItem(
                row = row,
                onClick = onOpenExerciseProgression?.let { cb -> { cb(row.exerciseId) } },
            )
            if (idx < model.rows.lastIndex) GooseHairlineDivider()
        }

        if (model.sessionMuscles.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            GooseHairlineDivider()
            Spacer(Modifier.height(8.dp))
            SessionMuscleStimulusFooter(muscles = model.sessionMuscles)
        }
    }
}

@Composable
private fun StrengthEarnedPrBanner(headline: String) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceElevated)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(tokens.signalRecoveryHigh),
        )
        Text(
            text = headline,
            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun StrengthLedgerSummaryStrip(model: UpgradedStrengthLedgerModel) {
    val tokens = GooseTheme.tokens
    val setsSub = if (model.unpricedBodyweightSets > 0) {
        "${model.unpricedBodyweightSets} BW sets"
    } else {
        "Working"
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        GooseHairlineDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StrengthSummaryCell(
                label = "SETS",
                value = "${model.workingSets}",
                sub = setsSub,
                modifier = Modifier.weight(1f),
            )
            Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderGridRule))
            StrengthSummaryCell(
                label = "TONNAGE",
                value = formatTonnageHeader(model.tonnageKg),
                sub = "Vol load",
                modifier = Modifier.weight(1f),
            )
            Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderGridRule))
            StrengthSummaryCell(
                label = "DENSITY",
                value = model.densityKgPerMin?.let { "${it.roundToInt()} kg/m" } ?: "—",
                sub = "Pace",
                modifier = Modifier.weight(1f),
            )
            Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderGridRule))
            StrengthSummaryCell(
                label = "SESSION RPE",
                value = model.loadAu?.let { "${it.roundToInt()} AU" } ?: "—",
                sub = "sRPE load",
                modifier = Modifier.weight(1f),
            )
        }
        GooseHairlineDivider()
    }
}

@Composable
private fun StrengthSummaryCell(
    label: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier.padding(horizontal = 6.dp)) {
        Text(label, style = GooseType.MonoLabel.copy(color = tokens.contentTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(2.dp))
        Text(value, style = GooseType.MonoValue.copy(color = tokens.contentPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(1.dp))
        Text(sub, style = GooseType.MonoCaption.copy(color = tokens.contentTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun StrengthExerciseLedgerItem(
    row: UpgradedStrengthExerciseRow,
    onClick: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val transcriptAnnotated = remember(row.transcriptSegments, tokens) {
        buildAnnotatedString {
            row.transcriptSegments.forEachIndexed { idx, seg ->
                if (idx > 0) {
                    withStyle(SpanStyle(color = tokens.contentTertiary)) { append(" · ") }
                }
                val segColor = if (seg.isWarmup) tokens.contentTertiary else tokens.contentSecondary
                withStyle(SpanStyle(color = segColor)) { append(seg.text) }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .then(
                if (onClick != null) Modifier.goosePressable(pressedScale = 0.985f, role = Role.Button, onClick = onClick)
                else Modifier,
            )
            .padding(vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (row.isSuperset) "SS · ${row.title}" else row.title,
                    style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (row.muscleSubtitle != null) {
                    Text(
                        text = row.muscleSubtitle,
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (row.primaryPrBadge != null) {
                    Box(
                        modifier = Modifier
                            .clip(GooseShapes.Subtle)
                            .background(tokens.surfaceElevated)
                            .border(0.5.dp, tokens.signalRecoveryHigh.copy(alpha = 0.65f), GooseShapes.Subtle)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = row.primaryPrBadge,
                            style = GooseType.MonoLabel.copy(
                                color = tokens.signalRecoveryHigh,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            maxLines = 1,
                        )
                    }
                }
                Text(
                    text = row.headlineValueText,
                    style = GooseType.MonoValue.copy(color = tokens.signalStrain),
                    maxLines = 1,
                    modifier = Modifier.widthIn(min = 48.dp),
                )
            }
        }

        Spacer(Modifier.height(5.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (transcriptAnnotated.isNotEmpty()) transcriptAnnotated else buildAnnotatedString { append("${row.workingSets} working sets") },
                style = GooseType.MonoCaption,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (row.sparklineValues.size >= 2 || row.vsPreviousText != null) {
                Spacer(Modifier.width(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ExerciseInlineSparkline(
                        values = row.sparklineValues,
                        accent = if (row.primaryPrBadge != null) tokens.signalRecoveryHigh else tokens.signalStrain,
                    )
                    if (row.vsPreviousText != null) {
                        val deltaPositive = row.vsPreviousText.startsWith("+")
                        Text(
                            text = row.vsPreviousText,
                            style = GooseType.MonoCaption.copy(
                                color = if (deltaPositive) tokens.signalRecoveryHigh else tokens.contentSecondary,
                            ),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionMuscleStimulusFooter(muscles: List<SessionMuscleStimulusItem>) {
    val tokens = GooseTheme.tokens
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "SESSION MUSCLE STIMULUS",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            maxLines = 1,
        )
        Spacer(Modifier.height(6.dp))
        muscles.take(6).forEachIndexed { idx, m ->
            val stateColor = muscleStateColor(m.state, tokens)
            val setsDesc = buildList {
                if (m.directSets > 0) add("${m.directSets} primary")
                if (m.indirectSets > 0) add("${m.indirectSets} secondary")
            }.joinToString(" · ")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(modifier = Modifier.size(5.dp).clip(CircleShape).background(stateColor))
                    Text(
                        text = m.displayName,
                        style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = setsDesc,
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = m.state.label.uppercase(Locale.US),
                    style = GooseType.MonoLabel.copy(color = stateColor),
                    maxLines = 1,
                )
            }
            if (idx < minOf(muscles.lastIndex, 5)) {
                Spacer(Modifier.height(2.dp))
            }
        }
    }
}

@Composable
internal fun GooseWorkoutRouteTrackPanel(
    trackPoints: List<TimedRoutePoint>,
    workoutStartTs: Long,
    durationS: Double,
    recordedDistanceM: Double?,
    scrubTimestampSec: Long?,
    unitSystem: UnitSystem = UnitSystem.METRIC,
    modifier: Modifier = Modifier,
) {
    if (trackPoints.size < 2) return
    val tokens = GooseTheme.tokens
    val latLngs = remember(trackPoints) { trackPoints.map { RouteMath.LatLng(it.lat, it.lon) } }
    val scrubSnap = remember(trackPoints, scrubTimestampSec, workoutStartTs, durationS, recordedDistanceM) {
        resolveRouteScrubState(trackPoints, scrubTimestampSec, workoutStartTs, durationS, recordedDistanceM)
    }
    val paceText = UnitFormatter.paceFromSecPerKm(scrubSnap.paceSecPerKm, unitSystem)
    val distText = UnitFormatter.distanceFromMeters(scrubSnap.totalDistanceM, unitSystem)
    val trailingText = if (scrubSnap.elapsedSec != null) {
        "${GooseWorkoutHrMath.formatElapsed(scrubSnap.elapsedSec)} · $paceText"
    } else {
        "$distText · $paceText"
    }

    GooseInstrumentPanel(
        title = "GPS ROUTE TRACK",
        trailing = trailingText,
        trailingColor = if (scrubSnap.activeIndex != null) tokens.signalStrain else tokens.contentSecondary,
        modifier = modifier,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(132.dp)
                .clip(GooseShapes.Card)
                .background(tokens.surfaceSlab)
                .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                .semantics { contentDescription = "GPS route track, $distText, pace $paceText" },
        ) {
            RouteTrackStaticLayer(latLngs = latLngs, tokens = tokens)
            RouteTrackPositionOverlay(
                latLngs = latLngs,
                activeIndexProvider = { scrubSnap.activeIndex },
                tokens = tokens,
            )
        }
    }
}

@Composable
private fun RouteTrackStaticLayer(
    latLngs: List<RouteMath.LatLng>,
    tokens: GooseTokens,
) {
    val staticMod = remember(latLngs, tokens) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val pad = 14.dp.toPx()
                val pts = RouteMath.normalizeToBox(latLngs, size.width, size.height, pad)
                val path = Path()
                pts.forEachIndexed { i, (x, y) ->
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val dotR = 3.dp.toPx()
                val startPt = pts.firstOrNull()?.let { Offset(it.first, it.second) }
                val endPt = pts.lastOrNull()?.let { Offset(it.first, it.second) }
                val hairline = 0.5.dp.toPx()
                onDrawBehind {
                    drawLine(tokens.borderHairline, Offset(0f, size.height * 0.5f), Offset(size.width, size.height * 0.5f), hairline)
                    drawLine(tokens.borderHairline, Offset(size.width * 0.5f, 0f), Offset(size.width * 0.5f, size.height), hairline)
                    if (pts.size >= 2) {
                        drawPath(path, color = tokens.signalStrain, style = stroke)
                    }
                    startPt?.let { drawCircle(tokens.signalRecoveryHigh, radius = dotR, center = it) }
                    endPt?.let { drawCircle(tokens.contentPrimary, radius = dotR, center = it) }
                }
            }
    }
    Spacer(modifier = staticMod)
}

@Composable
private fun RouteTrackPositionOverlay(
    latLngs: List<RouteMath.LatLng>,
    activeIndexProvider: () -> Int?,
    tokens: GooseTokens,
) {
    val latestProvider by rememberUpdatedState(activeIndexProvider)
    val overlayMod = remember(latLngs, tokens) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val pad = 14.dp.toPx()
                val pts = RouteMath.normalizeToBox(latLngs, size.width, size.height, pad)
                val haloR = 6.dp.toPx()
                val dotR = 3.5.dp.toPx()
                onDrawBehind {
                    val idx = latestProvider() ?: return@onDrawBehind
                    val xy = pts.getOrNull(idx) ?: return@onDrawBehind
                    val center = Offset(xy.first, xy.second)
                    drawCircle(tokens.chartHaloKnockout, radius = haloR, center = center)
                    drawCircle(tokens.contentPrimary, radius = dotR, center = center)
                }
            }
    }
    Spacer(modifier = overlayMod)
}

@Composable
internal fun GooseWorkoutSailingPanel(
    report: SailingSessionReport,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val driftColor = when (report.driftSeverity) {
        CardiacDriftSeverity.LOW -> tokens.signalRecoveryHigh
        CardiacDriftSeverity.MODERATE -> tokens.signalRecoveryMid
        CardiacDriftSeverity.HIGH -> tokens.signalWarning
    }
    val trailing = report.distanceNm?.let {
        String.format(Locale.US, "%.1f NM · %s", it, report.driftSeverity.label)
    } ?: report.driftSeverity.label

    GooseInstrumentPanel(
        title = "ON-WATER SAILING TELEMETRY",
        trailing = trailing,
        trailingColor = driftColor,
        modifier = modifier,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                WorkoutSailingCell(
                    label = "Z1–Z2 ISOMETRIC",
                    value = "${report.isometricZ1Z2BasePct.roundToInt()}%",
                    sub = "Hiking / helm base",
                    accent = tokens.signalSleep,
                    modifier = Modifier.weight(1f),
                )
                Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderGridRule))
                WorkoutSailingCell(
                    label = "Z4–Z5 TACK BURSTS",
                    value = "${report.tackBurstCount} bursts",
                    sub = report.peakBurstHr?.let { "Peak ${it.roundToInt()} bpm" } ?: "None detected",
                    accent = tokens.signalWarning,
                    modifier = Modifier.weight(1f),
                )
            }
            GooseHairlineDivider()
            Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                val sign = if (report.cardiacDriftPct >= 0.0) "+" else ""
                WorkoutSailingCell(
                    label = "CARDIAC DRIFT",
                    value = "$sign${String.format(Locale.US, "%.1f", report.cardiacDriftPct)}%",
                    sub = "${report.firstWindowBaselineHr.roundToInt()} → ${report.finalWindowBaselineHr.roundToInt()} bpm",
                    accent = driftColor,
                    modifier = Modifier.weight(1f),
                )
                Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderGridRule))
                WorkoutSailingCell(
                    label = "ELECTROLYTE DEBT",
                    value = "${report.estimatedSodiumLossMg.roundToInt()} mg Na+",
                    sub = "${String.format(Locale.US, "%.1f", report.estimatedFluidLossLiters)} L fluid",
                    accent = tokens.signalStrain,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun WorkoutSailingCell(
    label: String,
    value: String,
    sub: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier.padding(horizontal = 8.dp, vertical = 10.dp)) {
        Text(label, style = GooseType.MonoLabel.copy(color = tokens.contentTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(4.dp))
        Text(value, style = GooseType.MonoValue.copy(color = accent), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(2.dp))
        Text(sub, style = GooseType.MonoCaption.copy(color = tokens.contentSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
