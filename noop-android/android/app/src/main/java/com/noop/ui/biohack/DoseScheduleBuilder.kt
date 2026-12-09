package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.R
import com.noop.biohack.pk.TitrationStep
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSearchField
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.today.formatCompactDecimal
import com.noop.widget.DoseLoopPrefs
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

private data class EditableTitrationStep(
    val amountText: String,
    val durationDaysText: String,
)

@Composable
internal fun DoseScheduleBuilder(
    selectedDate: LocalDate,
    zone: ZoneId,
    allCompounds: List<PkCompoundSpec>,
    initialCompoundId: String?,
    recentCompoundIds: Set<String>,
    onAnswerReminders: (Boolean) -> Unit,
    onSaveSchedule: (DoseSchedule) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val prioritized = remember(allCompounds) {
        allCompounds.filter { it.titrationCadence.isNotEmpty() } + allCompounds.filter { it.titrationCadence.isEmpty() }
    }
    val canonicalInitialId = remember(initialCompoundId, prioritized) {
        resolveCanonicalPkCompoundId(initialCompoundId, prioritized)
    }
    var selectedSpec by remember(canonicalInitialId, prioritized.size) {
        val match = canonicalInitialId?.let { id -> prioritized.firstOrNull { it.id.equals(id, ignoreCase = true) } } ?: prioritized.first()
        mutableStateOf(match)
    }
    var weeklyCadence by remember(selectedSpec.id) {
        val defaultInterval = selectedSpec.titrationCadence.firstOrNull()?.intervalHours ?: 168.0
        mutableStateOf(defaultInterval >= 72.0)
    }
    val stepRows = remember(selectedSpec.id) {
        mutableStateListOf<EditableTitrationStep>().apply {
            if (selectedSpec.titrationCadence.isNotEmpty()) {
                selectedSpec.titrationCadence.forEach { st ->
                    add(EditableTitrationStep(formatCompactDecimal(st.doseQuantity.amount, 2), st.durationDays.toString()))
                }
            } else {
                add(EditableTitrationStep(formatCompactDecimal(selectedSpec.defaultDose.amount, 2), "28"))
            }
        }
    }
    var submitted by remember(selectedSpec.id) { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    // B2: reminders are off until the wearer answers, once, here on their first schedule; the row is on until they say no.
    val askReminders = remember { DoseLoopPrefs.remindersAnswer(context) == null }
    var remindMe by remember { mutableStateOf(true) }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        Text(
            text = "Recurring cadence & titration schedule",
            style = GooseType.RowTitle.copy(color = tokens.contentPrimary),
        )
        Text(
            text = "Reference cadence — follow prescriber instructions. Schedules never fabricate logged doses; confirm each dose explicitly.",
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )

        CompoundCatalogSelector(
            allCompounds = prioritized,
            selectedCompoundId = selectedSpec.id,
            recentCompoundIds = recentCompoundIds,
            onSelect = { spec ->
                selectedSpec = spec
                errorText = null
            },
        )

        GooseUnderlineTabs(
            items = listOf(true to "Weekly (7 days)", false to "Daily"),
            selected = weeklyCadence,
            onSelect = { weeklyCadence = it },
        )

        stepRows.forEachIndexed { idx, step ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "Step ${idx + 1}", style = GooseType.Caption.copy(color = tokens.contentTertiary))
                GooseTextField(
                    value = step.amountText,
                    onValueChange = { stepRows[idx] = step.copy(amountText = it); submitted = false },
                    label = "Dose",
                    suffix = selectedSpec.defaultDose.unit.symbol,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f),
                )
                GooseTextField(
                    value = step.durationDaysText,
                    onValueChange = { stepRows[idx] = step.copy(durationDaysText = it); submitted = false },
                    label = "Days",
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                if (stepRows.size > 1) {
                    GooseTextDoor("Remove", onClick = { stepRows.removeAt(idx); submitted = false })
                }
            }
        }

        GooseGhostButton(
            text = "Add titration step",
            onClick = {
                val lastAmt = stepRows.lastOrNull()?.amountText ?: formatCompactDecimal(selectedSpec.defaultDose.amount, 2)
                stepRows.add(EditableTitrationStep(lastAmt, "28"))
                submitted = false
            },
            modifier = Modifier.fillMaxWidth(),
        )

        errorText?.let { Text(text = it, style = GooseType.Caption.copy(color = tokens.signalWarning)) }

        if (askReminders) {
            GooseSwitchRow(
                title = stringResource(R.string.doses_s_remind_first),
                subtitle = null,
                checked = remindMe,
                onCheckedChange = { remindMe = it },
            )
        }

        GoosePrimaryButton(
            text = "Save recurring schedule",
            onClick = {
                if (submitted) return@GoosePrimaryButton
                val intervalHours = if (weeklyCadence) 168.0 else 24.0
                val builtSteps = mutableListOf<TitrationStep>()
                for ((idx, row) in stepRows.withIndex()) {
                    val amt = row.amountText.trim().toDoubleOrNull()
                    val days = row.durationDaysText.trim().toIntOrNull()
                    if (amt == null || !amt.isFinite() || amt <= 0.0 || days == null || days <= 0) {
                        errorText = "Step ${idx + 1}: enter valid positive dose and duration days."
                        return@GoosePrimaryButton
                    }
                    val qty = DoseQuantity(amt, selectedSpec.defaultDose.unit)
                    builtSteps.add(TitrationStep(idx, qty, intervalHours, days, "${qty.formatCompact()} ${if (weeklyCadence) "weekly" else "daily"}"))
                }
                submitted = true
                if (askReminders) onAnswerReminders(remindMe)
                onSaveSchedule(
                    DoseSchedule(
                        id = "sched_${selectedSpec.id}_${UUID.randomUUID().toString().take(6)}",
                        compoundId = selectedSpec.id,
                        startEpochSec = selectedDate.atTime(8, 0).atZone(zone).toEpochSecond(),
                        active = true,
                        steps = builtSteps,
                        route = selectedSpec.defaultRoute,
                        formulation = selectedSpec.defaultFormulation,
                        note = "Reference cadence — follow prescriber instructions.",
                    ),
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun CompoundCatalogSelector(
    allCompounds: List<PkCompoundSpec>,
    selectedCompoundId: String,
    recentCompoundIds: Set<String>,
    onSelect: (PkCompoundSpec) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var query by remember { mutableStateOf("") }
    val visibleCompounds = remember(allCompounds, query, recentCompoundIds, selectedCompoundId) {
        filterCompoundsForPicker(allCompounds, query, recentCompoundIds, selectedCompoundId, maxResults = 8)
    }

    GooseSearchField(
        query = query,
        onQueryChange = { query = it },
        placeholder = "Search compounds",
        onClear = { query = "" },
    )
    Spacer(Modifier.height(GooseSpacing.S4))
    if (visibleCompounds.isEmpty()) {
        Text("No matching compounds for \"$query\".", style = GooseType.Caption.copy(color = tokens.contentSecondary))
    } else {
        GooseSectionLabel("Compound")
        visibleCompounds.forEach { spec ->
            key(spec.id) {
                val active = spec.id == selectedCompoundId
                GooseRecordRow(
                    title = formatPkChipLabel(spec),
                    subtitle = spec.defaultRoute.label,
                    leadingDotColor = GooseCompoundColors.forCompound(spec.id),
                    trailingText = if (active) "Selected" else null,
                    trailingColor = if (active) tokens.contentDoor else tokens.contentPrimary,
                    showChevron = false,
                    onClick = { onSelect(spec) },
                )
            }
        }
    }
}
