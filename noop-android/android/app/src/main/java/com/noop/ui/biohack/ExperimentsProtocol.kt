package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import com.noop.biohack.ConfounderType
import com.noop.biohack.EffectDirection
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.ProtocolState
import com.noop.biohack.TrialRecord
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.UnitFamily
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import java.util.Locale

private val PROTOCOL_PHASES = listOf("Hypothesis", "Baseline", "Active", "Washout", "Verdict")
private val OUTCOME_CHOICES = listOf(PrimaryMetric.HRV_MS, PrimaryMetric.RHR_BPM, PrimaryMetric.DEEP_SLEEP_MIN)

/** "Phase 3 of 5 · Active" for the protocol's current step. */
internal fun formatProtocolPhase(stepperIndex: Int): String {
    val index = stepperIndex.coerceIn(0, PROTOCOL_PHASES.lastIndex)
    return "Phase ${index + 1} of ${PROTOCOL_PHASES.size} · ${PROTOCOL_PHASES[index]}"
}

/** The active protocol: phase, what is being tested, progress, and the one or two actions today allows. */
@Composable
internal fun ExperimentProtocol(
    trial: TrialRecord?,
    todayDate: String,
    todayMetricValue: Double?,
    todayConfounders: Set<ConfounderType>,
    customCompounds: List<PkCompoundSpec>,
    compoundOverrides: Map<String, PkCompoundOverride>,
    onLogDoseToday: (TrialRecord, Boolean) -> Unit,
    onAdvanceState: (TrialRecord) -> Unit,
    onCreateNew: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    if (trial == null) {
        GooseEmptyState(
            title = "No active experiment",
            reason = "Lock a hypothesis, one outcome and a washout before you start.",
            actionLabel = "New experiment",
            onAction = onCreateNew,
        )
        return
    }
    val protocol = trial.protocol
    Text(formatProtocolPhase(trial.state.stepperIndex), style = GooseType.Caption.copy(color = tokens.signalLabActive))
    Text(formatActiveProtocolHeadline(protocol), style = GooseType.CardTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
    Text("${protocol.timingRule} · Outcome: ${protocol.primaryMetric.displayName}", style = GooseType.Caption)
    Text(protocol.competingHypothesis, style = GooseType.Caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
    Spacer(Modifier.height(GooseSpacing.S12))
    GooseStatStrip(
        cells = listOf(
            GooseStatCell(label = "Baseline", value = "${trial.baselineObservations.size}/${protocol.baselineDaysRequired} d"),
            GooseStatCell(label = "Active", value = "${trial.activeObservations.size}/${protocol.activeDaysRequired} d"),
            GooseStatCell(label = "Taken", value = "${"%.0f".format(trial.adherencePct)}%"),
            GooseStatCell(label = "Washout", value = "${trial.consecutiveCleanWashoutDays}/${protocol.washoutDays} d"),
        ),
    )
    val progress = computeActivePhaseProgress(trial.activeObservations.size, protocol.activeDaysRequired)
    GooseProportionTrack(
        modifier = Modifier.padding(top = GooseSpacing.S8),
        shares = listOf(GooseProportionShare(progress, if (progress >= 1f) tokens.signalRecoveryHigh else tokens.signalLabActive)),
    )
    remember(trial, customCompounds, compoundOverrides) {
        formatActiveSteadyStateRampNote(trial, customCompounds, compoundOverrides)
    }?.let { Text(it, style = GooseType.Caption, maxLines = 1, overflow = TextOverflow.Ellipsis) }

    val hasMeasuredMetric = todayMetricValue != null && todayMetricValue.isFinite()
    val canAdvance = when (trial.state) {
        ProtocolState.HYPOTHESIS, ProtocolState.VERDICT_AUDIT -> true
        ProtocolState.BASELINE_GATE -> trial.canAdvanceFromBaseline
        ProtocolState.ACTIVE_STACK -> trial.canAdvanceFromActive
        ProtocolState.WASHOUT -> trial.canAdvanceFromWashout
        else -> false
    }
    Row(Modifier.fillMaxWidth().padding(top = GooseSpacing.S12), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        if (trial.state == ProtocolState.BASELINE_GATE || trial.state == ProtocolState.ACTIVE_STACK || trial.state == ProtocolState.WASHOUT) {
            GoosePrimaryButton(
                text = when (trial.state) {
                    ProtocolState.ACTIVE_STACK -> "Log taken"
                    ProtocolState.WASHOUT -> "Log clean day"
                    else -> "Log baseline"
                },
                enabled = hasMeasuredMetric,
                onClick = { onLogDoseToday(trial, trial.state == ProtocolState.ACTIVE_STACK) },
                modifier = Modifier.weight(1f),
            )
        }
        if (canAdvance) {
            GooseGhostButton(
                text = if (trial.state == ProtocolState.VERDICT_AUDIT) "Audit verdict" else "Advance phase",
                onClick = { onAdvanceState(trial) },
                modifier = Modifier.weight(1f),
            )
        }
    }
    val confounders = if (todayConfounders.isEmpty()) "" else " · Confounders: " + todayConfounders.joinToString { it.label }
    Text(
        text = if (hasMeasuredMetric) {
            val metric = protocol.primaryMetric
            val whole = metric == PrimaryMetric.HRV_MS || metric == PrimaryMetric.RHR_BPM || metric == PrimaryMetric.RECOVERY_PCT
            val value = String.format(Locale.US, if (whole) "%.0f" else "%.1f", todayMetricValue)
            "$todayDate · ${metric.displayName}: $value" + (if (metric.unit == "%") "%" else " ${metric.unit}") + confounders
        } else {
            "Waiting for today’s measured ${protocol.primaryMetric.displayName}" + confounders
        },
        modifier = Modifier.padding(top = GooseSpacing.S8),
        style = GooseType.Caption,
    )
}

/** Pre-registers a protocol: compound, dose, active and washout length, timing rule and the one outcome it is judged on. */
@Composable
internal fun NewExperimentDialog(
    nextTrialNumber: Int,
    customCompounds: List<PkCompoundSpec> = emptyList(),
    compoundOverrides: Map<String, PkCompoundOverride> = emptyMap(),
    onDismiss: () -> Unit,
    onFreeze: (String, Double, String, PrimaryMetric, EffectDirection, Int, Int) -> Unit,
) {
    var compound by remember { mutableStateOf("L-Theanine") }
    var doseText by remember { mutableStateOf("200") }
    var timing by remember { mutableStateOf("45 min pre-bed") }
    var metric by remember { mutableStateOf(PrimaryMetric.HRV_MS) }
    val guidance = remember(compound, customCompounds, compoundOverrides) {
        resolveTrialCompoundPkAdvice(compound, customCompounds, compoundOverrides)
    }
    var durationDraft by remember {
        mutableStateOf(TrialProtocolDurationDraft(guidance.suggestedActiveDays.toString(), guidance.suggestedWashoutDays.toString()))
    }
    LaunchedEffect(guidance.suggestedActiveDays, guidance.suggestedWashoutDays) {
        durationDraft = reconcileTrialProtocolDurationDraft(durationDraft, guidance)
    }
    val quickPicks = remember(customCompounds) {
        listOf(
            PkCompoundCatalog.L_THEANINE, PkCompoundCatalog.CAFFEINE, PkCompoundCatalog.MELATONIN_IR,
            PkCompoundCatalog.CREATINE_MONOHYDRATE, PkCompoundCatalog.SEMAGLUTIDE_SC, PkCompoundCatalog.TIRZEPATIDE_SC,
        ) + customCompounds.take(4)
    }
    val numeric = KeyboardOptions(keyboardType = KeyboardType.Number)

    GooseConfirmDialog(
        onDismissRequest = onDismiss,
        title = { Text("New experiment T-$nextTrialNumber", style = GooseType.CardTitle) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                Text("Locking the outcome, dose, active days and washout before the baseline keeps the result honest.", style = GooseType.Caption)
                GooseUnderlineTabs(
                    items = quickPicks.map { it.id to it.name.substringBefore(" (") },
                    selected = guidance.matchedCompound?.id.orEmpty(),
                    onSelect = { id ->
                        val spec = quickPicks.first { it.id == id }
                        compound = spec.name
                        val amount = if (spec.unitFamily == UnitFamily.MASS) spec.defaultDose.toCanonical() else spec.defaultDose.amount
                        doseText = if (amount >= 10.0) String.format(Locale.US, "%.0f", amount)
                        else String.format(Locale.US, "%.2f", amount).trimEnd('0').trimEnd('.')
                    },
                )
                GooseTextField(value = compound, onValueChange = { compound = it }, label = "Compound or intervention")
                Text(guidance.summaryBadge, style = GooseType.Caption.copy(color = GooseTheme.tokens.signalLabActive), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(guidance.advice.rationale, style = GooseType.Caption, maxLines = 3, overflow = TextOverflow.Ellipsis)
                GooseTextField(value = doseText, onValueChange = { doseText = it }, label = "Dose", suffix = "mg", keyboardOptions = numeric)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    GooseTextField(
                        value = durationDraft.activeDaysText,
                        onValueChange = { raw ->
                            val digits = raw.filter(Char::isDigit)
                            durationDraft = durationDraft.copy(activeDaysText = digits, activeEditedByUser = digits.isNotEmpty())
                        },
                        modifier = Modifier.weight(1f),
                        label = "Active",
                        suffix = "days",
                        keyboardOptions = numeric,
                    )
                    GooseTextField(
                        value = durationDraft.washoutDaysText,
                        onValueChange = { raw ->
                            val digits = raw.filter(Char::isDigit)
                            durationDraft = durationDraft.copy(washoutDaysText = digits, washoutEditedByUser = digits.isNotEmpty())
                        },
                        modifier = Modifier.weight(1f),
                        label = "Washout",
                        suffix = "days",
                        keyboardOptions = numeric,
                    )
                }
                GooseTextField(value = timing, onValueChange = { timing = it }, label = "Timing rule")
                GooseUnderlineTabs(
                    items = OUTCOME_CHOICES.map { it to it.displayName.substringBefore(" ") },
                    selected = metric,
                    onSelect = { metric = it },
                )
            }
        },
        dismissButton = { GooseGhostButton(text = "Cancel", onClick = onDismiss) },
        confirmButton = {
            GoosePrimaryButton(
                text = "Lock protocol",
                onClick = {
                    onFreeze(
                        compound.ifBlank { "Custom Stack" },
                        doseText.toDoubleOrNull()?.takeIf { it > 0.0 } ?: 100.0,
                        timing.ifBlank { "Daily" },
                        metric,
                        if (metric == PrimaryMetric.RHR_BPM) EffectDirection.DECREASE else EffectDirection.INCREASE,
                        durationDraft.washoutDaysText.toIntOrNull()?.coerceIn(1, 180) ?: guidance.suggestedWashoutDays,
                        durationDraft.activeDaysText.toIntOrNull()?.coerceIn(3, 180) ?: guidance.suggestedActiveDays,
                    )
                },
            )
        },
    )
}
