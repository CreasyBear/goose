package com.noop.ui.strain

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.noop.data.WorkoutRow
import com.noop.ui.WorkoutEditing
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.GooseLogic
import com.noop.ui.HrZoneSlice
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * One recorded session as a timed record: its start in the time column, then the end, length and average heart
 * rate. A session typed in by hand says so instead of printing an empty heart rate; [note] adds one more fact.
 */
@Composable
internal fun WorkoutRecord(workout: WorkoutRow, zone: ZoneId, onClick: (() -> Unit)? = null, note: String? = null) {
    val dates = rememberGooseDateFormats()
    val manual = if (WorkoutEditing.classify(workout.source) == com.noop.ui.WorkoutSource.MANUAL) {
        GooseSourceLabel.workoutManualNoHrNote(hasHr = workout.avgHr != null, strain = workout.strain)
    } else null
    GooseRecordRow(
        title = WorkoutEditing.displaySport(workout.sport),
        timeText = dates.time(workout.startTs, zone),
        subtitle = listOfNotNull(
            "to ${dates.time(workout.endTs, zone)}",
            GooseLogic.formatDurationMinutes(workout.sessionMinutes()),
            workout.avgHr?.let { "$it bpm" },
            manual,
            note,
        ).joinToString(" · "),
        subtitleMaxLines = 2,
        trailingText = workout.strain?.let { GooseLogic.formatStrainFromEffort(it) },
        showChevron = onClick != null,
        onClick = onClick,
    )
}

/**
 * Time in each heart-rate zone, every row on one leading column: a dot, the zone, its time and its share of the
 * whole as a track. Rows for time outside the zones (zone 0) take the same shape. Each zone row shows its
 * heart-rate range and share of the session; [basis] says what the zones are measured against.
 */
@Composable
internal fun HeartRateZones(
    zones: List<HrZoneSlice>,
    basis: String? = null,
    emptyText: String = "No data",
    showBottomRule: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    GooseSection(title = "Heart rate zones", showBottomRule = showBottomRule) {
        val shown = zones.filter { it.minutes > 0.0 }
        if (shown.none { it.zone > 0 }) {
            Text(emptyText, style = GooseType.Body.copy(color = tokens.contentTertiary))
            return@GooseSection
        }
        shown.forEachIndexed { i, slice ->
            val color = if (slice.zone == 0) tokens.contentTertiary else tokens.zoneColors.getOrElse(slice.zone - 1) { tokens.signalStrain }
            val hasRange = slice.zone > 0 && slice.rangeLabel.isNotBlank()
            GooseRecordRow(
                title = if (slice.zone == 0) slice.name else "Zone ${slice.zone} · ${slice.name.lowercase().replaceFirstChar { it.uppercase() }}",
                subtitle = "${GooseWorkoutHrMath.plainRangeLabel(slice.rangeLabel)} · ${(slice.fraction * 100).roundToInt()}%"
                    .takeIf { hasRange },
                leadingDotColor = color,
                trailingText = GooseLogic.formatDurationMinutes(slice.minutes),
                showChevron = false,
                expanded = null,
                onClick = null,
                belowContent = { GooseProportionTrack(shares = listOf(GooseProportionShare(slice.fraction, color))) },
            )
            if (i < shown.lastIndex) GooseHairlineDivider()
        }
        if (basis != null) Text(basis, style = GooseType.Caption.copy(color = tokens.contentTertiary))
    }
}
