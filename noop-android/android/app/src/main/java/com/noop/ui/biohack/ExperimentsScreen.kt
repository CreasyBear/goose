package com.noop.ui.biohack

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.BiohackTrialStoreOps
import com.noop.biohack.ConfounderType
import com.noop.biohack.DailyTrialObservation
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.Nof1ProtocolEngine
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.ProtocolState
import com.noop.biohack.ResolvedMealTiming
import com.noop.biohack.TrialRecord
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseDivergingEffectBar
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.nutrition.NutritionDaySummary
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private fun signed1(v: Double): String = String.format(Locale.US, "%+.1f", v).replace('-', '−')

/** "+4.2 ms · 95% CI +1.0 to +7.4" for a difference in [unit]. */
internal fun formatEffectWithInterval(effect: Double, low: Double?, high: Double?, unit: String): String {
    val head = signed1(effect) + if (unit == "%") "%" else " $unit"
    return if (low != null && high != null) "$head · 95% CI ${signed1(low)} to ${signed1(high)}" else head
}

/**
 * Experiments (N-of-1): the active protocol, today's stack and timing, journal findings that can be promoted to an
 * experiment, and every archived result with its 95% interval. [nutrition] is the food area's day summary, placed by the caller.
 */
@Composable
fun ExperimentsScreen(
    selectedDate: LocalDate,
    onBack: () -> Unit,
    onOpenSailingBiomarkers: () -> Unit,
    onOpenSubstances: (() -> Unit)? = null,
    nutrition: @Composable (NutritionDaySummary, ResolvedMealTiming?, ZoneId) -> Unit = { _, _, _ -> },
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val metabolicMutex = remember { Mutex() }
    var refreshTick by remember { mutableIntStateOf(0) }
    var state by remember { mutableStateOf(LabScreenState()) }
    var rankedJournalFindings by remember(selectedDate) { mutableStateOf<List<JournalImpactRow>>(emptyList()) }
    var showNewTrialDialog by remember { mutableStateOf(false) }
    var pendingPromoteFinding by remember { mutableStateOf<JournalImpactRow?>(null) }
    val zone = remember { ZoneId.systemDefault() }
    val dayKey = selectedDate.toString()
    val plannedBedtimeSec = remember(selectedDate) { PkSnapshotLoader.bedtimeFor(selectedDate, zone) }

    // Day-scoped refresh only; the 365-day journal evaluation below never re-runs on a quick tap.
    LaunchedEffect(selectedDate, refreshTick) {
        state = loadExperimentsDayOffMain(context, selectedDate, zone, metabolicMutex)
    }
    LaunchedEffect(selectedDate) {
        rankedJournalFindings = loadPromotableJournalFindingsOffMain(context, selectedDate)
    }

    val resolvedMealTiming = remember(state.nutritionSummary.latestMealEpochSec, state.metabolicLog, plannedBedtimeSec) {
        Pharmacokinetics.resolveMealTiming(
            foodLogLastMealEpochSec = state.nutritionSummary.latestMealEpochSec,
            manualOverrideEpochSec = state.metabolicLog?.lastMealEpochSec,
            bedtimeEpochSec = state.metabolicLog?.bedtimeEpochSec ?: plannedBedtimeSec,
            rhrNadirOffsetHours = state.metabolicLog?.rhrNadirOffsetHours,
        )
    }

    fun promoteFindingToTrial(finding: JournalImpactRow) {
        val nowSec = Instant.now().epochSecond
        scope.launch(Dispatchers.IO) {
            val store = BiohackStoreProvider.get(context)
            val activated = runCatching {
                BiohackTrialStoreOps.activateNewTrial(store, nowSec) { trialId, hypothesisId ->
                    Nof1ProtocolEngine.promoteFromJournalImpact(
                        finding = finding, trialId = trialId, hypothesisId = hypothesisId, frozenAtEpochSec = nowSec,
                    )
                }
            }.getOrNull()
            if (activated != null) withContext(Dispatchers.Main) { refreshTick++ }
        }
    }
    fun readMetabolic(): MetabolicDayLog =
        BiohackStoreProvider.get(context).metabolicLog(dayKey) ?: MetabolicDayLog(date = dayKey, bedtimeEpochSec = plannedBedtimeSec)
    fun mutateMetabolic(transform: (MetabolicDayLog) -> MetabolicDayLog) {
        scope.launch(Dispatchers.IO) {
            val updated = applySerializedMetabolicMutation(
                mutex = metabolicMutex,
                readLatest = ::readMetabolic,
                writeUpdated = { next -> BiohackStoreProvider.get(context).saveMetabolicLog(next) },
                transform = transform,
            )
            withContext(Dispatchers.Main) {
                state = state.copy(metabolicLog = updated)
                refreshTick++
            }
        }
    }
    fun toggleConfounder(confounder: ConfounderType) {
        scope.launch(Dispatchers.IO) {
            val updated = applySerializedConfounderToggle(
                mutex = metabolicMutex,
                confounder = confounder,
                readLatest = ::readMetabolic,
                writeUpdated = { next -> BiohackStoreProvider.get(context).saveMetabolicLog(next) },
            )
            withContext(Dispatchers.Main) {
                state = state.copy(metabolicLog = updated)
                refreshTick++
            }
        }
    }
    fun logObservation(trial: TrialRecord, taken: Boolean) {
        val metricVal = state.todayPrimaryMetricValue?.takeIf { it.isFinite() } ?: return
        scope.launch(Dispatchers.IO) {
            val store = BiohackStoreProvider.get(context)
            val confs = metabolicMutex.withLock { store.metabolicLog(dayKey)?.confounders.orEmpty() }
            store.saveTrial(
                Nof1ProtocolEngine.recordObservation(trial, DailyTrialObservation(dayKey, metricVal, doseTaken = taken, confounders = confs)),
            )
            withContext(Dispatchers.Main) { refreshTick++ }
        }
    }
    fun advance(trial: TrialRecord) {
        val nowSec = Instant.now().epochSecond
        scope.launch(Dispatchers.IO) {
            val store = BiohackStoreProvider.get(context)
            val next = runCatching {
                when (trial.state) {
                    ProtocolState.HYPOTHESIS -> Nof1ProtocolEngine.beginBaselineGate(trial, nowSec)
                    ProtocolState.BASELINE_GATE -> Nof1ProtocolEngine.startActiveStack(trial, nowSec)
                    ProtocolState.ACTIVE_STACK -> Nof1ProtocolEngine.beginWashout(trial, nowSec)
                    ProtocolState.WASHOUT -> Nof1ProtocolEngine.enterVerdictAudit(trial, nowSec)
                    ProtocolState.VERDICT_AUDIT -> Nof1ProtocolEngine.finalizeVerdict(
                        trial = trial, evidenceId = "E-${BiohackTrialStoreOps.nextTrialNumber(store)}", nowSec = nowSec,
                    )
                    else -> trial
                }
            }.getOrNull()
            if (next != null) {
                store.saveTrial(next)
                withContext(Dispatchers.Main) { refreshTick++ }
            }
        }
    }
    val edge = Modifier.padding(horizontal = GooseSpacing.PageEdge)

    GoosePageShell(
        title = "Experiments",
        onBack = onBack,
        trailing = { GooseTextDoor(text = "New", onClick = { showNewTrialDialog = true }) },
    ) {
        item(key = "active") {
            GooseSection(title = "Active experiment", trailingDoor = state.activeTrial?.protocol?.trialId) {
                ExperimentProtocol(
                    trial = state.activeTrial,
                    todayDate = dayKey,
                    todayMetricValue = state.todayPrimaryMetricValue,
                    todayConfounders = state.metabolicLog?.confounders.orEmpty(),
                    customCompounds = state.customCompounds,
                    compoundOverrides = state.compoundOverrides,
                    onLogDoseToday = ::logObservation,
                    onAdvanceState = ::advance,
                    onCreateNew = { showNewTrialDialog = true },
                )
            }
        }
        item(key = "stack") {
            ExperimentDayStack(
                selectedDate = selectedDate,
                zone = zone,
                state = state,
                resolvedMealTiming = resolvedMealTiming,
                plannedBedtimeSec = plannedBedtimeSec,
                onMutateMetabolic = ::mutateMetabolic,
                onToggleConfounder = ::toggleConfounder,
                onDataChanged = { refreshTick++ },
                onOpenSubstances = onOpenSubstances,
            )
        }
        item(key = "nutrition") { nutrition(state.nutritionSummary, resolvedMealTiming, zone) }
        item(key = "journal_candidates") {
            GooseSection(title = "From your journal", trailingDoor = "${rankedJournalFindings.size} ranked") {
                if (rankedJournalFindings.isEmpty()) {
                    Text(
                        "Nothing to promote yet. A finding needs ${JournalImpactEngine.MIN_GROUP_SIZE} days with and " +
                            "${JournalImpactEngine.MIN_GROUP_SIZE} days without.",
                        style = GooseType.Caption,
                    )
                }
                rankedJournalFindings.forEach { finding ->
                    val delta = finding.effectDelta ?: return@forEach
                    val metric = Nof1ProtocolEngine.primaryMetricForJournalOutcome(finding.outcome) ?: PrimaryMetric.HRV_MS
                    val scale = journalEffectScale(delta, finding.ciLow, finding.ciHigh)
                    GooseRecordRow(
                        title = "${finding.displayName} · ${finding.outcome}",
                        subtitle = formatEffectWithInterval(delta, finding.ciLow, finding.ciHigh, metric.unit) +
                            " · ${finding.nYes} with, ${finding.nNo} without",
                        trailingText = "Promote",
                        trailingColor = tokens.contentDoor,
                        showChevron = false,
                        onClick = { if (state.activeTrial == null) promoteFindingToTrial(finding) else pendingPromoteFinding = finding },
                        belowContent = {
                            GooseDivergingEffectBar(
                                value = delta / scale,
                                color = if (finding.excludesZero) tokens.signalLabActive else tokens.contentSecondary,
                                ci = if (finding.ciLow != null && finding.ciHigh != null) (finding.ciLow!! / scale)..(finding.ciHigh!! / scale) else null,
                            )
                        },
                    )
                }
            }
        }
        item(key = "results_label") {
            GooseSection(title = "Results", trailingDoor = "${state.evidenceLedger.size} archived", showBottomRule = false) {
                if (state.evidenceLedger.isEmpty()) {
                    Text("Finished experiments land here with their 95% interval, whatever the result.", style = GooseType.Caption)
                }
            }
        }
        items(state.evidenceLedger, key = { it.evidenceId }) { entry ->
            val ef = entry.effect
            val verdictColor = when (entry.verdict) {
                ProtocolState.CONFIRMED -> tokens.signalRecoveryHigh
                ProtocolState.NEGATIVE -> tokens.contentSecondary
                ProtocolState.CONFOUNDED -> tokens.signalWarning
                else -> tokens.signalRecoveryMid
            }
            val scale = max(max(abs(ef.ciLower95), abs(ef.ciUpper95)), ef.practicalThreshold * 2.0).coerceAtLeast(1.0) * 1.15
            GooseRecordRow(
                title = "${entry.compound} · ${entry.primaryMetric.displayName}",
                modifier = edge,
                subtitle = entry.verdict.label + " · " + formatEffectWithInterval(ef.pointEstimate, ef.ciLower95, ef.ciUpper95, ef.metric.unit),
                subtitleColor = verdictColor,
                leadingDotColor = verdictColor,
                showChevron = false,
                belowContent = {
                    Column {
                        GooseDivergingEffectBar(
                            value = ef.pointEstimate / scale,
                            color = verdictColor,
                            ci = (ef.ciLower95 / scale)..(ef.ciUpper95 / scale),
                        )
                        Text(
                            if (entry.observedConfounders.isNotEmpty()) {
                                "Confounded by " + entry.observedConfounders.joinToString { it.label }
                            } else {
                                "Counts as real past ±${formatForestBound(ef.practicalThreshold)} ${ef.metric.unit} · " +
                                    "taken ${"%.0f".format(entry.adherencePct)}% of days"
                            },
                            style = GooseType.Caption,
                        )
                    }
                },
            )
        }
        item(key = "sailing_link") {
            GooseRecordRow(
                title = "Sailing and biomarkers",
                modifier = edge,
                subtitle = "Cardiac drift, tack bursts and bloodwork",
                onClick = onOpenSailingBiomarkers,
            )
        }
    }

    if (showNewTrialDialog) {
        NewExperimentDialog(
            nextTrialNumber = state.nextTrialNumber,
            customCompounds = state.customCompounds,
            compoundOverrides = state.compoundOverrides,
            onDismiss = { showNewTrialDialog = false },
            onFreeze = { compound, doseMg, timing, metric, direction, washoutDays, activeDaysRequired ->
                val nowSec = Instant.now().epochSecond
                showNewTrialDialog = false
                scope.launch(Dispatchers.IO) {
                    val store = BiohackStoreProvider.get(context)
                    BiohackTrialStoreOps.activateNewTrial(store, nowSec) { trialId, hypothesisId ->
                        val created = Nof1ProtocolEngine.createFrozenTrial(
                            trialId = trialId,
                            hypothesisId = hypothesisId,
                            hypothesisStatement = "$compound (${formatTrialDoseMgLabel(doseMg)}, $timing) shifts ${metric.displayName}",
                            competingHypothesis = "H0: Natural longitudinal drift or confounders explain shift",
                            compound = compound,
                            doseMg = doseMg,
                            timingRule = timing,
                            primaryMetric = metric,
                            expectedDirection = direction,
                            activeDaysRequired = activeDaysRequired,
                            washoutDays = washoutDays,
                            frozenAtEpochSec = nowSec,
                        )
                        Nof1ProtocolEngine.beginBaselineGate(created, nowSec)
                    }
                    withContext(Dispatchers.Main) { refreshTick++ }
                }
            },
        )
    }

    pendingPromoteFinding?.let { finding ->
        val metric = Nof1ProtocolEngine.primaryMetricForJournalOutcome(finding.outcome) ?: PrimaryMetric.HRV_MS
        GooseConfirmDialog(
            onDismissRequest = { pendingPromoteFinding = null },
            title = { Text("Replace the active experiment?", style = GooseType.CardTitle) },
            text = {
                Text(
                    "${finding.displayName} → ${metric.displayName} (" +
                        formatEffectWithInterval(finding.effectDelta ?: 0.0, null, null, metric.unit) +
                        ", ${finding.nYes} days with, ${finding.nNo} without). This replaces " +
                        (state.activeTrial?.protocol?.trialId ?: "the current protocol") + ".",
                    style = GooseType.Caption,
                )
            },
            dismissButton = { GooseGhostButton(text = "Cancel", onClick = { pendingPromoteFinding = null }) },
            confirmButton = {
                GoosePrimaryButton(text = "Promote", onClick = {
                    pendingPromoteFinding = null
                    promoteFindingToTrial(finding)
                })
            },
        )
    }
}
