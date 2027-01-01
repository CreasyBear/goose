package com.noop.ui.sleep

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontWeight
import com.noop.alarm.SmartAlarmStore
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseCustomModal
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseScale
import com.noop.ui.designsystem.OrbSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.ScaleSpec
import com.noop.ui.designsystem.Send

/** The one time picker: the Core-14 radial dial with hour and minute steppers, in the app's confirm dialog. */
@Composable
internal fun GooseTimePickerDialog(
    title: String,
    initialMinutes: Int,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val day = SmartAlarmStore.MINUTES_PER_DAY
    var minutes by rememberSaveable(initialMinutes) { mutableIntStateOf(((initialMinutes % day) + day) % day) }
    val shown = GooseSleepPlannerLogic.formatClockMinutes(minutes)
    fun step(id: String, label: String, glyph: String) = OrbSpec(OrbSpec.Kind.Action, glyph, Action(id, label))
    val send: Send = { event ->
        when (val command = event.command) {
            is Event.Command.Adjust -> minutes = Math.floorMod(command.quantum, day.toLong()).toInt()
            is Event.Command.Commit -> onConfirm(minutes)
            Event.Command.Dismiss -> onDismiss()
            Event.Command.Activate -> minutes = Math.floorMod(minutes + (TIME_PICKER_STEPS[event.id] ?: 0), day)
            else -> Unit
        }
    }
    GooseCustomModal(onDismissRequest = onDismiss) {
        CoreText(title, size = 18, weight = FontWeight.Bold)
        GooseScale(
            ScaleSpec(
                mode = ScaleSpec.Mode.RadialDial, axis = ScaleSpec.Axis.Horizontal,
                min = 0L, max = day - 1L, value = minutes.toLong(), step = 5L, unit = "min",
                id = "time-picker", label = title, cyclic = true, instantMs = minutes * 60_000L,
                display = shown, spoken = "$title $shown",
                controls = ScaleSpec.Controls(decrease = "5 minutes earlier", increase = "5 minutes later", apply = "Save"),
            ),
            send = send,
        )
        GooseRow(
            RowSpec(
                RowSpec.Mode.Standard, title = "Hour",
                accessory = RowSpec.Accessory.Stepper(step("hour-", "One hour earlier", "−"), step("hour+", "One hour later", "+")),
            ),
            {}, {}, send = send,
        )
        GooseRow(
            RowSpec(
                RowSpec.Mode.Standard, title = "Minute",
                accessory = RowSpec.Accessory.Stepper(step("minute-", "One minute earlier", "−"), step("minute+", "One minute later", "+")),
            ),
            {}, {}, send = send,
        )
    }
}

private val TIME_PICKER_STEPS = mapOf("hour-" to -60, "hour+" to 60, "minute-" to -1, "minute+" to 1)
