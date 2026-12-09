package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.noop.biohack.JournalQuantity
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.today.boundEditedDoseEpochSec
import com.noop.ui.today.captureInstantSec
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID

internal fun stagedJournalDose(name: String, quantity: JournalQuantity, occurrenceId: String): StagedIntakeItem.Dose {
    val compoundId = "journal_" + UUID.nameUUIDFromBytes(name.lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8))
    val spec = PkCompoundSpec(
        id = compoundId,
        name = name,
        category = PkCompoundCategory.CUSTOM,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(0.0, DoseUnit.MG),
        model = KineticModel.HomeostaticIntake(refusalReason = "Journal entry"),
        provenance = PkProvenance(PkProvenanceTier.USER_CUSTOM, "User entry"),
        qualitativeNotes = "",
    )
    return StagedIntakeItem.Dose(
        key = "dose:$compoundId",
        compoundSpec = spec,
        label = name,
        quantity = spec.defaultDose,
        doseUnknown = true,
        journalQuantity = quantity,
        occurrenceId = occurrenceId,
    )
}

@Composable
internal fun JournalDoseFields(
    name: String,
    initial: JournalQuantity?,
    action: String,
    enabled: Boolean,
    onSubmit: (JournalQuantity) -> Unit,
) {
    var amount by rememberSaveable(name) { mutableStateOf(initial?.amount.orEmpty()) }
    var unit by rememberSaveable(name) { mutableStateOf(initial?.unit.orEmpty()) }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        Text(name, style = GooseType.CardTitle)
        Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseTextField(
                value = amount,
                onValueChange = { amount = it },
                label = "Amount",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f),
            )
            GooseTextField(
                value = unit,
                onValueChange = { unit = it },
                label = "Unit",
                modifier = Modifier.weight(1f),
            )
        }
        GoosePrimaryButton(
            text = action,
            enabled = enabled && JournalQuantity.isValid(amount.trim(), unit),
            onClick = { onSubmit(JournalQuantity(amount.trim(), unit.trim())) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

internal fun resolvePickedDoseTimeEpochSec(
    currentEpochSec: Long,
    hour: Int,
    minute: Int,
    zone: ZoneId,
    editing: Boolean,
    nowEpochSec: Long = Instant.now().epochSecond,
): Long {
    val civilDate = Instant.ofEpochSecond(currentEpochSec).atZone(zone).toLocalDate()
    val candidate = captureInstantSec(civilDate, LocalTime.of(hour, minute), zone, logical = false)
    return if (editing) boundEditedDoseEpochSec(candidate, currentEpochSec, nowEpochSec) else candidate
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DoseDateTimeFields(epoch: Long, zone: ZoneId, editing: Boolean = false, onChange: (Long) -> Unit) {
    val local = Instant.ofEpochSecond(epoch).atZone(zone)
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    val tokens = GooseTheme.tokens
    val dates = BindModelClock()
    fun commit(candidate: Long) {
        onChange(if (editing) boundEditedDoseEpochSec(candidate, epoch, Instant.now().epochSecond) else candidate)
        dialog = null
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
        GooseKeyValueRow("Date", dates.dayMonthYear(local.toLocalDate()), onClick = { dialog = "date" }, modifier = Modifier.weight(1.4f))
        GooseKeyValueRow("Time", dates.time(epoch, zone), onClick = { dialog = "time" }, modifier = Modifier.weight(1f))
    }
    if (dialog == "date") {
        val state = rememberDatePickerState(initialSelectedDateMillis = local.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        val colors = DatePickerDefaults.colors(
            containerColor = tokens.surfaceSlab,
            titleContentColor = tokens.contentSecondary,
            headlineContentColor = tokens.contentPrimary,
            weekdayContentColor = tokens.contentSecondary,
            dayContentColor = tokens.contentPrimary,
            selectedDayContentColor = tokens.contentOnActionPrimary,
            selectedDayContainerColor = tokens.surfaceActionPrimary,
            todayContentColor = tokens.contentPrimary,
            todayDateBorderColor = tokens.signalLabActive,
            yearContentColor = tokens.contentPrimary,
            selectedYearContentColor = tokens.contentOnActionPrimary,
            selectedYearContainerColor = tokens.surfaceActionPrimary,
        )
        DatePickerDialog(
            colors = colors,
            onDismissRequest = { dialog = null },
            confirmButton = {
                TextButton(
                    enabled = state.selectedDateMillis != null,
                    onClick = {
                        val day = Instant.ofEpochMilli(checkNotNull(state.selectedDateMillis)).atZone(ZoneOffset.UTC).toLocalDate()
                        commit(local.with(day).toEpochSecond())
                    },
                ) { Text("Set date", style = GooseType.CardTitle, color = tokens.contentPrimary) }
            },
            dismissButton = {
                TextButton(onClick = { dialog = null }) { Text("Cancel", style = GooseType.Body, color = tokens.contentSecondary) }
            },
        ) {
            DatePicker(
                state,
                colors = colors,
                title = {
                    Text(
                        "Date taken",
                        Modifier.padding(start = GooseSpacing.S24, top = GooseSpacing.S16),
                        style = GooseType.CardTitle,
                        color = tokens.contentPrimary,
                    )
                },
            )
        }
    }
    if (dialog == "time") {
        val state = rememberTimePickerState(
            initialHour = local.hour,
            initialMinute = local.minute,
            is24Hour = dates.is24Hour,
        )
        GooseConfirmDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Time taken", style = GooseType.CardTitle.copy(color = tokens.contentPrimary)) },
            text = {
                TimePicker(
                    state = state,
                    colors = TimePickerDefaults.colors(
                        clockDialColor = tokens.surfaceElevated,
                        clockDialSelectedContentColor = tokens.contentOnActionPrimary,
                        clockDialUnselectedContentColor = tokens.contentPrimary,
                        selectorColor = tokens.surfaceActionPrimary,
                        containerColor = tokens.surfaceSlab,
                        timeSelectorSelectedContainerColor = tokens.surfaceActionPrimary,
                        timeSelectorUnselectedContainerColor = tokens.surfaceElevated,
                        timeSelectorSelectedContentColor = tokens.contentOnActionPrimary,
                        timeSelectorUnselectedContentColor = tokens.contentPrimary,
                    ),
                )
            },
            confirmButton = {
                GooseTextDoor("Save", onClick = {
                    commit(resolvePickedDoseTimeEpochSec(epoch, state.hour, state.minute, zone, editing))
                })
            },
            dismissButton = {
                GooseTextDoor("Cancel", onClick = { dialog = null })
            },
        )
    }
}
