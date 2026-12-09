package com.noop.ui.strain

import androidx.compose.foundation.layout.size
import com.noop.ui.goose.ChartBand
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartMarker
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.GooseDrilldownRoute
import com.noop.ui.GooseDrilldownRouter
import com.noop.ui.GooseLogic
import com.noop.ui.trends.GooseLongitudinalOverlayMath
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.GooseRoute
import com.noop.ui.biohack.PkBiometricMetric
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.YAxisDomain
import com.noop.ui.biohack.formatConsumerCompoundName
import com.noop.ui.goose.percentileLinear
import com.noop.ui.biohack.recordedQuantity
import com.noop.ui.workoutHistoryTarget
import com.noop.ui.designsystem.*

import com.noop.biohack.DoseEvent
import com.noop.biohack.PkOverlaySnapshot
import com.noop.data.WorkoutRow
import com.noop.ui.WorkoutEditing
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

internal data class HistoryRecord(
    val id: String,
    val instant: Long,
    val summary: String,
    val destination: GooseRoute,
)

internal data class PreviousHistory(
    val subject: String,
    val anchor: HistoryRecord,
    val records: List<HistoryRecord>,
    val chart: GooseChartSeries?,
    val chartStatus: String? = null,
    val canRetry: Boolean = false,
    val compoundHistory: GooseRoute.BodyLoadPk? = null,
    val bounceBack: SportBounceBackProfile? = null,
    val comparison: SessionBounceBackComparison? = null,
) {
    val doses get() = anchor.destination is GooseRoute.DoseDetail
}

internal fun doseHistory(
    doseId: String,
    doses: List<DoseEvent>,
    compoundId: String?,
    overlay: PkOverlaySnapshot?,
    revision: Long,
    zone: ZoneId,
): PreviousHistory {
    val anchor = doses.first { it.id == doseId }
    val records = doses.map { dose ->
        val day = Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(zone).toLocalDate()
        val amount = dose.recordedQuantity() ?: "Amount unrecorded"
        val route = dose.route.label.takeIf { dose.journalQuantity == null }
        val facts = listOfNotNull(amount, route, dose.note.takeIf(String::isNotBlank))
        HistoryRecord(dose.id, dose.takenAtEpochSec, facts.joinToString(" · "), GooseRoute.DoseDetail(dose.id, day.toEpochDay()))
    }
    val entry = records.first { it.id == doseId }
    val chart = overlay?.takeIf { it.nonKineticResult == null && it.saturationTimeline == null }?.let {
        val series = GooseLongitudinalOverlayMath.buildPkOverlaySeries(
            it, PkBiometricMetric.RHR, false, emptyMap(), revision, zone.id,
        ).first
        val positions = series.points.associate { pt -> pt.day to pt.xFraction }
        val doseTicks = records.mapNotNull { row ->
            val date = com.noop.biohack.pk.DoseNight.wakeDate(row.instant, zone)
            positions[date]?.let { x -> ChartMarker(x, row.instant, "Dose", detailText = row.summary) }
        }
        series.copy(title = "Night resting heart rate", kicker = "30 DAYS", markers = series.markers + doseTicks, plainMarkerLabels = true)
    }
    return PreviousHistory(
        subject = formatConsumerCompoundName(compoundId ?: anchor.compoundId, overlay?.compound?.name ?: anchor.compoundName),
        anchor = entry, records = records, chart = chart,
        chartStatus = if (chart == null) "No night overlay for this dose." else null,
        compoundHistory = compoundId?.let {
            GooseRoute.BodyLoadPk(GoosePkTab.MG_OVERLAY_30_90, (entry.destination as GooseRoute.DoseDetail).epochDay, it)
        },
    )
}

internal fun sessionHistory(
    target: GooseDrilldownRoute.Workout, workouts: List<WorkoutRow>, revision: Long, zone: ZoneId,
): PreviousHistory? {
    val subject = WorkoutEditing.displaySport(target.sport).trim()
    val rows = workouts.filter { WorkoutEditing.displaySport(it.sport).trim().equals(subject, ignoreCase = true) }
        .sortedWith(compareByDescending<WorkoutRow> { it.startTs }.thenByDescending { it.deviceId }
            .thenByDescending { it.source }.thenByDescending { it.endTs }.thenByDescending { it.sport })
    val anchor = target.findIn(rows) ?: return null
    val anchorIndex = rows.indexOf(anchor)
    val records = rows.map { row ->
        val ref = workoutHistoryTarget(row)
        val facts = listOfNotNull(
            GooseLogic.formatDurationMinutes(row.sessionMinutes()),
            row.avgHr?.let { "$it bpm" }, row.strain?.let { "${GooseLogic.formatStrainFromEffort(it)} strain" },
        )
        HistoryRecord(GooseDrilldownRouter.serializeRoute(ref), row.startTs, facts.joinToString(" · "),
            GooseRoute.Drilldown(ref, workoutSnapshot = row))
    }
    val earliest = rows.last().startTs
    val span = rows.first().startTs - earliest
    val fractions = rows.map { if (span > 0) (it.startTs - earliest).toDouble() / span else 0.5 }
    val points = rows.indices.reversed().map { i ->
        val row = rows[i]
        ChartPoint(
            xKey = records[i].id, xFraction = fractions[i], epochS = row.startTs,
            day = Instant.ofEpochSecond(row.startTs).atZone(zone).toLocalDate(),
            value = GooseLogic.effortToWhoopStrain(row.strain),
            startFraction = if (i == rows.lastIndex) 0.0 else (fractions[i] + fractions[i + 1]) / 2,
            endFraction = if (i == 0) 1.0 else (fractions[i] + fractions[i - 1]) / 2,
        )
    }
    val dates = com.noop.ui.designsystem.GooseDateFormats(is24Hour = false, locale = Locale.UK) // day-first: "5 Dec 2026"
    val values = points.mapNotNull { it.value }.sorted()
    val band = if (values.size >= 4) ChartBand(percentileLinear(values, 0.25), percentileLinear(values, 0.75), "MIDDLE 50%") else null
    val chart = GooseChartSeries(
        datasetKey = DatasetKey(subject, "session_strain", "all", zone.id, revision),
        kicker = "STRAIN", title = "Session strain", unit = "/21",
        points = points, markStyle = ChartMarkStyle.DOTS, colorRole = GooseChartColorRole.STRAIN,
        explicitYDomain = YAxisDomain(0.0, 21.0), explicitYTicks = listOf(0.0, 7.0, 14.0, 21.0),
        baselineBand = band,
        markers = if (rows.size > 1) listOf(ChartMarker(fractions[anchorIndex], target.startTs, "This session")) else emptyList(),
        plainMarkerLabels = true,
        yFormatter = GooseLogic::formatStrain, valueFormatter = GooseLogic::formatStrain,
        xTicks = listOf(points.first(), points.last()).distinctBy { it.day }.map { PositionedXTick(it.xFraction, it.day?.let(dates::dayMonthYear).orEmpty()) },
        restSummaryValue = GooseLogic.formatStrainFromEffort(rows[anchorIndex].strain), restSummaryTag = "THIS SESSION",
        restLegendText = band?.let { "Middle 50% of ${values.size} scored sessions" },
        supportsDayJump = false,
    )
    return PreviousHistory(subject, records[anchorIndex], records, chart)
}

internal fun WorkoutRow.sessionMinutes(): Double = (durationS ?: (endTs - startTs).toDouble()) / 60.0
