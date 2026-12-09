package com.noop.ui.today

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseOdometer
import com.noop.ui.designsystem.GooseScrubTrack
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.performGooseConfirm
import com.noop.ui.designsystem.performGooseGestureEnd
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.rememberUndoTouchGuard
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * Quiet top whisper coordinate line above the dial (`Date · Today · time` + sync/import provenance).
 * Renders the two [GooseType.Coordinate] (`11.sp`) labels directly so TalkBack reads them
 * naturally without a masking semantics override.
 */
@Composable
internal fun TodayWhisperClockLine(
    selectedDate: LocalDate,
    isToday: Boolean,
    nowEpochSec: Long,
    zone: ZoneId,
    peripheralAlpha: Float,
    provenanceLabel: String? = null,
    emphasizeProvenance: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val dateLabel = dates.weekdayDayMonth(selectedDate)
    val nowTime = dates.time(nowEpochSec, zone)
    // The navigator above already names the day, so today's line is just `Today · 1:35 AM` (B-03).
    val leftLabel = if (isToday) "Today · $nowTime" else dateLabel
    val rightLabel = provenanceLabel?.takeIf { it.isNotBlank() } ?: if (isToday) "Today" else dateLabel
    val rightColor = if (emphasizeProvenance) tokens.contentSecondary else tokens.contentTertiary
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = GooseSpacing.PageEdge)
            .alpha(peripheralAlpha),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = leftLabel,
            style = GooseType.Coordinate.copy(color = tokens.contentTertiary),
            maxLines = 2,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = rightLabel,
            style = GooseType.Coordinate.copy(color = rightColor),
            maxLines = 2,
            textAlign = TextAlign.End,
        )
    }
}

/**
 * Transient What-If ghost simulator under [SpectralField]: toggles a hypothetical Espresso + L-Theanine dose,
 * lets the user drag its time across `08:00..20:00` via a `>= 48.dp` handle, rolls bedtime caffeine,
 * and keeps the sleep-latency line honest until `14` N-of-1 tagged nights exist.
 */
@Composable
internal fun TodayWhatIfSimulator(
    enabled: Boolean,
    ghostEpochSec: Long,
    windowStartEpochSec: Long,
    bedtimeEpochSec: Long,
    projectedBedtimeCaffeineMg: Double,
    taggedLatencyNightsCount: Int,
    zone: ZoneId,
    peripheralAlpha: Float,
    onToggleEnabled: () -> Unit,
    onGhostEpochChange: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val caffeineColor = GooseCompoundColors.forCompound(PkCompoundCatalog.CAFFEINE.id, tokens)
    val bedtimeLabel = dates.time(bedtimeEpochSec, zone)
    val roundedBedMg = projectedBedtimeCaffeineMg.roundToInt()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = GooseSpacing.PageEdge)
            .alpha(peripheralAlpha),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = GooseSpacing.TouchTarget)
                .clickable(role = Role.Button, onClick = onToggleEnabled),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = TodayTimeStreamEngine.resolveWhatIfControlLine(enabled, ghostEpochSec, zone, dates),
                style = GooseType.Caption.copy(
                    color = if (enabled) tokens.contentPrimary else tokens.contentSecondary,
                ),
            )
        }

        if (enabled) {
            TodayGhostDragControl(
                ghostEpochSec = ghostEpochSec,
                windowStartEpochSec = windowStartEpochSec,
                zone = zone,
                accentColor = caffeineColor,
                onGhostEpochChange = onGhostEpochChange,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Caffeine at $bedtimeLabel ",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
                GooseOdometer(
                    text = "$roundedBedMg",
                    style = GooseType.Caption,
                    color = if (roundedBedMg > 0) caffeineColor else tokens.contentPrimary,
                    liveRegionPolite = true,
                )
                Text(
                    text = " mg est.",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
            }
            Spacer(Modifier.height(GooseSpacing.S4))
            Text(
                text = TodayTimeStreamEngine.resolveSleepLatencyHonestyText(taggedLatencyNightsCount),
                style = GooseType.Caption.copy(color = tokens.contentTertiary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun TodayGhostDragControl(
    ghostEpochSec: Long,
    windowStartEpochSec: Long,
    zone: ZoneId,
    accentColor: androidx.compose.ui.graphics.Color,
    onGhostEpochChange: (Long) -> Unit,
) {
    val dates = rememberGooseDateFormats()
    val view = LocalView.current
    val ghostTimeLabel = dates.time(TodayTimeStreamEngine.clampGhostDoseEpochSec(ghostEpochSec, windowStartEpochSec), zone)
    val startTickLabel = dates.hourLabel(8)
    val endTickLabel = dates.hourLabel(20)
    // The track spans 8 AM..8 PM under the same span of the field above, so the handle sits under the ghost dose.
    Row(Modifier.fillMaxWidth()) {
        Spacer(Modifier.weight(2f))
        GooseScrubTrack(
            fraction = TodayTimeStreamEngine.ghostToTrackFraction(ghostEpochSec, windowStartEpochSec),
            startLabel = startTickLabel,
            endLabel = endTickLabel,
            accent = accentColor,
            contentDescription = "Ghost espresso time handle at $ghostTimeLabel, drag between $startTickLabel and $endTickLabel",
            onScrub = { f -> onGhostEpochChange(TodayTimeStreamEngine.trackFractionToGhostEpochSec(f, windowStartEpochSec)) },
            onScrubEnd = { view.performGooseGestureEnd() },
            modifier = Modifier.weight(12f),
        )
        Spacer(Modifier.weight(10f))
    }
}

/**
 * 1-tap due dose check-in directly below the continuous stream. Uses lowercase `"due "` / `"overdue "`
 * so calendar due-list selectors remain unique, wraps cleanly across 2 lines at `1.3x` font scale,
 * locks min height at `>= 64.dp`, and offers an inline `4s` [rememberUndoTouchGuard] `Undo` action.
 */
@Composable
internal fun TodayStreamDueCheckin(
    item: PkPendingScheduleItem,
    isLogged: Boolean,
    canUndo: Boolean,
    showOpticalPulse: Boolean,
    zone: ZoneId,
    peripheralAlpha: Float,
    onLogClick: () -> Unit,
    onUndoClick: () -> Unit,
    modifier: Modifier = Modifier,
    nowEpochSec: Long = Instant.now().epochSecond,
) {
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val view = LocalView.current
    val compoundColor = GooseCompoundColors.forCompound(item.compoundId, tokens)
    val guard = rememberUndoTouchGuard("stream_due_${item.slotKey}")
    val timeStr = dates.time(item.scheduledEpochSec, zone)
    val dueStatus = formatTodayDueStatus(item, nowEpochSec, timeStr, capitalize = false)
    val labelText = when {
        isLogged -> "${dueLabel(item)} · logged"
        else -> "${dueLabel(item)} · $dueStatus"
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = GooseSpacing.PageEdge)
            .alpha(peripheralAlpha),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = GooseSpacing.TouchTarget + GooseSpacing.S8)
                .padding(vertical = GooseSpacing.S12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (showOpticalPulse) "◉" else "●",
                style = GooseType.Caption.copy(
                    color = if (isLogged || showOpticalPulse) compoundColor else compoundColor.copy(alpha = 0.28f),
                ),
                maxLines = 1,
            )
            Spacer(Modifier.width(GooseSpacing.S12))
            Text(
                text = labelText,
                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                maxLines = 2,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(GooseSpacing.S8))
            if (!isLogged) {
                GooseTextDoor(
                    text = "Log",
                    onClick = {
                        view.performGooseConfirm()
                        onLogClick()
                    },
                )
            } else if (canUndo) {
                GooseTextDoor(
                    text = "Undo",
                    onClick = { guard.claim { onUndoClick() } },
                    modifier = guard.position,
                )
            }
        }
        GooseHairlineDivider()
    }
}
