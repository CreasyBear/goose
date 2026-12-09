package com.noop.ui.sleep

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.GooseLogic
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.designsystem.GooseRecordRow
import java.time.LocalTime
import androidx.compose.ui.Modifier
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.ui.biohack.SleepOvernightSummary
import java.time.ZoneId
import com.noop.ui.designsystem.rememberGooseDateFormats
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.fillMaxWidth
import java.time.LocalDate
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.SleepUiState
import com.noop.ui.today.GooseAskCoachDoor
import com.noop.ui.today.buildSleepAskCoachSummary
import com.noop.ui.today.rememberAskCoachAllowed

/**
 * What was on board, then the night's links to its history: every row names its number. The substance rows come
 * first, then the night's timing, the week, the nights, and naps and records.
 */
@Composable
internal fun SleepNightLinks(
    scored: Boolean,
    matchedData: GooseSleepSnapshot?,
    records: List<SleepRecord>,
    averages: SleepAverages,
    pk: PkPreSleepContextSnapshot?,
    zone: ZoneId,
    onSection: (SleepNightSection) -> Unit,
    onHistory: () -> Unit,
    onMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    onOpenDoseDetail: (String, Long) -> Unit,
    onOpenBodyLoadPk: (Long) -> Unit,
) {
    val reg = matchedData?.regularity
    val dates = rememberGooseDateFormats()
    Column(Modifier.fillMaxWidth()) {
        if (scored && pk != null) SleepOvernightSummary(pk, zone, onOpenDoseDetail) {
            onOpenBodyLoadPk(pk.priorEveningDay.toEpochDay())
        }
        if (scored) {
            // The stored midpoint is minutes after midnight, on the same clock as the chart.
            val midpoint = (reg?.midsleepMeanMin ?: reg?.midsleepMin)?.let {
                val m = ((it % 1440) + 1440).toInt() % 1440
                dates.time(LocalTime.of(m / 60, m % 60))
            }
            val spread = reg?.let { r -> r.midsleepSdMin?.takeIf { r.nightsUsed >= 2 } }?.let { " ±${it.roundToInt()}m" }.orEmpty()
            // Bed and wake times are on the chart; the row carries regularity and the midpoint only.
            GooseRecordRow(title = "Sleep timing",
                subtitle = reg?.sri?.let { "Regularity ${it.roundToInt()}" },
                trailingText = midpoint?.let { "Midpoint $it$spread" } ?: "—", onClick = { onSection(SleepNightSection.TIMING) })
        }
        GooseRecordRow(title = "Sleep week",
            trailingText = averages.weekSleepMinutes?.let { "avg ${GooseLogic.formatDurationMinutes(it)}" } ?: "—", onClick = onHistory)
        GooseRecordRow(title = "Every night",
            trailingText = averages.monthSleepMinutes?.let { "30-day avg ${GooseLogic.formatDurationMinutes(it)}" } ?: "—",
            onClick = { onMetric(GooseMetricKey.SleepMinutes, GooseChartRange.D30) })
        val naps = matchedData?.naps.orEmpty()
        val coverage = matchedData?.sleepProvenance?.coverage?.let {
            "${GooseSleepProvenanceText.coveragePercentText(it.hrSeconds, it.expectedSeconds)} HR"
        }
        GooseRecordRow(title = "Naps and records",
            trailingText = listOfNotNull(
                if (naps.isEmpty()) "no naps" else "${naps.size} ${if (naps.size == 1) "nap" else "naps"}",
                records.size.takeIf { it > 0 }?.let { "$it records" },
                coverage,
            ).joinToString(" · "),
            onClick = { onSection(SleepNightSection.NAPS) })
    }
}

@Composable
internal fun SleepAskCoach(
    selectedDate: LocalDate,
    sleepState: SleepUiState,
    dates: GooseDateFormats,
    onAskCoach: ((title: String, summary: String) -> Unit)?,
) {
    if (onAskCoach == null || sleepState !is SleepUiState.Scored || !rememberAskCoachAllowed()) return
    val b = sleepState.breakdown
    val day = sleepState.day
    val night = sleepState.night
    GooseAskCoachDoor(
        title = "Ask Coach about this night",
        subtitle = dates.weekdayDayMonth(selectedDate),
        onClick = {
            val summary = buildSleepAskCoachSummary(
                dateLabel = selectedDate.toString(),
                restPct = day?.rest,
                asleepMin = b.asleepMin,
                inBedMin = b.inBedMin,
                deepMin = b.deepMin,
                remMin = b.remMin,
                lightMin = b.lightMin,
                awakeMin = b.awakeMin,
                efficiencyPct = b.efficiencyPct,
                hrvMs = night?.hrv ?: day?.hrv,
                restingHr = night?.restingHr ?: day?.restingHr,
            )
            onAskCoach("Sleep · $selectedDate", summary)
        },
    )
}

/** After a delete: what happened, and the way back. */
@Composable
internal fun SleepDeletedUndo(onUndo: () -> Unit) {
    GooseStatusStrip(
        title = "Sleep deleted",
        detail = "The day's figures were rescored",
        dotColor = GooseTheme.tokens.signalWarning,
        actionLabel = "Undo",
        onAction = onUndo,
    )
}
