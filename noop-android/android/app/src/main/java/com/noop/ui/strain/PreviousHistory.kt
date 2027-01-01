package com.noop.ui.strain

import com.noop.domain.ChartMarker
import com.noop.domain.GooseChartSeries

import com.noop.ui.trends.GooseLongitudinalOverlayMath
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.biohack.PkBiometricMetric
import com.noop.ui.biohack.doseDay
import com.noop.ui.biohack.formatConsumerCompoundName
import com.noop.ui.biohack.recordedQuantity
import com.noop.ui.designsystem.*

import com.noop.biohack.DoseEvent
import com.noop.biohack.PkOverlaySnapshot
import com.noop.data.WorkoutRow
import java.time.ZoneId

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
        // The app's own day, not the calendar's: a 01:00 dose belongs to the evening before it.
        val day = doseDay(dose, zone)
        val amount = dose.recordedQuantity() ?: "Amount unrecorded"
        val route = dose.recordedRoute?.let { com.noop.biohack.format.GooseFormatter.route(it) }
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
            val date = com.noop.domain.nightAfterDose(row.instant, zone)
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

internal fun WorkoutRow.sessionMinutes(): Double = GooseSession(this, null).minutes
