package com.noop.ui.sleep

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.noop.core.CoreRead
import androidx.compose.material3.ExperimentalMaterial3Api
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import androidx.compose.material.icons.Icons
import java.time.Instant
import java.time.LocalDate
import androidx.compose.ui.Modifier
import com.noop.ui.RegisterGooseLandscapeBlocker
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.Text
import java.time.ZoneId
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.noop.ui.designsystem.rememberGooseDateFormats
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.analytics.SleepEditWindow

/** Edit a night's bedtime and wake time, merge or unmerge split sleep, or delete the night. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SleepEditSheet(
    night: CoreRead.Night,
    nightActions: List<NightActions> = emptyList(),
    onSave: suspend (Long, Long) -> String?,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val zone = remember { ZoneId.systemDefault() }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var startTs by remember(night.startTs) { mutableLongStateOf(night.startTs) }
    var endTs by remember(night.endTs) { mutableLongStateOf(night.endTs) }
    val reason = SleepEditWindow.refusal(startTs, endTs, System.currentTimeMillis() / 1000L)
    val valid = reason == null
    val scope = rememberCoroutineScope()
    var saveError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var pickingBed by remember { mutableStateOf<Boolean?>(null) }

    GooseModalSheet(onDismissRequest = onDismiss, sheetState = sheetState, title = "Edit sleep") {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
            GooseKeyValueRow(
                key = dates.timeRange(Instant.ofEpochSecond(startTs), Instant.ofEpochSecond(endTs), zone),
                value = GooseSleepProvenanceText.formatSleepEditDurationPreview(startTs, endTs),
                delta = GooseSleepProvenanceText.formatSleepEditDelta(night.startTs, night.endTs, startTs, endTs),
                valueColor = if (valid) tokens.contentPrimary else tokens.signalWarning,
            )
            GooseStepperRow(title = "Bedtime", subtitle = "5 minute steps", valueText = dates.time(startTs, zone),
                onDecrement = { startTs -= 300L }, onIncrement = { if (startTs + 600L < endTs) startTs += 300L },
                canDecrement = true, canIncrement = startTs + 600L < endTs)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                GooseTextDoor(text = "Set time ›", onClick = { pickingBed = true })
            }
            GooseHairlineDivider()
            GooseStepperRow(title = "Wake time", subtitle = "5 minute steps", valueText = dates.time(endTs, zone),
                onDecrement = { if (endTs - 600L > startTs) endTs -= 300L }, onIncrement = { endTs += 300L },
                canDecrement = endTs - 600L > startTs, canIncrement = true)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                GooseTextDoor(text = "Set time ›", onClick = { pickingBed = false })
            }
            GooseHairlineDivider()
            (saveError ?: reason)?.let {
                Text(it, Modifier.padding(top = GooseSpacing.S8), style = GooseType.Caption.copy(color = tokens.signalWarning))
            }
            Spacer(Modifier.height(GooseSpacing.S16))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                GooseGhostButton(text = "Cancel", onClick = onDismiss, modifier = Modifier.weight(1f))
                GoosePrimaryButton(
                    text = "Save",
                    enabled = valid && !saving,
                    onClick = {
                        if (!saving) {
                            saving = true
                            scope.launch { saveError = onSave(startTs, endTs); saving = false }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            SleepEditOverrides(nightActions = nightActions)
            Spacer(Modifier.height(GooseSpacing.S16))
            GooseHairlineDivider()
            Spacer(Modifier.height(GooseSpacing.S12))
            GooseGhostButton(text = "Delete sleep", icon = Icons.Rounded.Delete, enabled = !saving, onClick = onDelete, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(GooseSpacing.S16))
        }
    }
    pickingBed?.let { bed ->
        val local = Instant.ofEpochSecond(if (bed) startTs else endTs).atZone(zone)
        GooseTimePickerDialog(
            title = if (bed) "Bedtime" else "Wake time",
            initialMinutes = local.hour * 60 + local.minute,
            is24Hour = dates.is24Hour,
            onConfirm = { minutes ->
                if (bed) startTs = SleepEditWindow.bedBefore(endTs, minutes) else endTs = SleepEditWindow.wakeAfter(startTs, minutes)
                saveError = null
                pickingBed = null
            },
            onDismiss = { pickingBed = null },
        )
    }
}

/** Add a nap by hand: start and end in five-minute steps, never in the future. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GooseAddNapSheet(
    selectedDate: LocalDate,
    error: String? = null,
    onSave: (Long, Long) -> Unit,
    onDismiss: () -> Unit,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val zone = remember { ZoneId.systemDefault() }
    val defaultStart = remember(selectedDate) {
        // Never in the future: a nap added on today's page before 13:30 starts 45 minutes before now.
        minOf(selectedDate.atTime(13, 30).atZone(zone).toEpochSecond(), System.currentTimeMillis() / 1000L - 45L * 60L)
    }
    var startTs by remember(selectedDate) { mutableLongStateOf(defaultStart) }
    var endTs by remember(selectedDate) { mutableLongStateOf(defaultStart + 45L * 60L) }
    val reason = SleepEditWindow.napRefusal(startTs, endTs, System.currentTimeMillis() / 1000L)
    val valid = reason == null

    GooseModalSheet(onDismissRequest = onDismiss, sheetState = sheetState, title = "Add nap", subtitle = dates.weekdayDayMonth(selectedDate)) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
            GooseKeyValueRow(
                key = dates.timeRange(Instant.ofEpochSecond(startTs), Instant.ofEpochSecond(endTs), zone),
                value = GooseSleepProvenanceText.formatNapDurationPreview(startTs, endTs),
                valueColor = if (valid) tokens.contentPrimary else tokens.signalWarning,
            )
            GooseStepperRow(title = "Nap start", subtitle = "5 minute steps", valueText = dates.time(startTs, zone),
                onDecrement = { startTs -= 300L }, onIncrement = { if (startTs + 600L < endTs) startTs += 300L },
                canDecrement = true, canIncrement = startTs + 600L < endTs)
            GooseHairlineDivider()
            GooseStepperRow(title = "Nap end", subtitle = "5 minute steps", valueText = dates.time(endTs, zone),
                onDecrement = { if (endTs - 600L > startTs) endTs -= 300L }, onIncrement = { endTs += 300L },
                canDecrement = endTs - 600L > startTs, canIncrement = true)
            GooseHairlineDivider()
            (reason ?: error)?.let {
                Text(it, Modifier.padding(top = GooseSpacing.S8), style = GooseType.Caption.copy(color = tokens.signalWarning))
            }
            Spacer(Modifier.height(GooseSpacing.S16))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                GooseGhostButton(text = "Cancel", onClick = onDismiss, modifier = Modifier.weight(1f))
                GoosePrimaryButton(text = "Save nap", icon = Icons.Rounded.Add, enabled = valid, onClick = { onSave(startTs, endTs) }, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(GooseSpacing.S16))
        }
    }
}
