package com.noop.ui.goose

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Sailing
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.BuildConfig
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.BiohackTrialStoreOps
import com.noop.biohack.ConfounderType
import com.noop.biohack.DailyTrialObservation
import com.noop.biohack.DoseEvent
import com.noop.biohack.EffectDirection
import com.noop.biohack.EvidenceEntry
import com.noop.biohack.JournalBehaviorRow
import com.noop.biohack.JournalCovariate
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.JournalImpactStatus
import com.noop.biohack.MealTimingClass
import com.noop.biohack.MealTimingSource
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.Nof1ProtocolEngine
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.PkCatalogRegistry
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.ProtocolState
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.biohack.StackCompound
import com.noop.biohack.TrialRecord
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkTrialAdvice
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreFood
import com.noop.core.CoreJournal
import com.noop.core.CoreRead
import com.noop.ui.CoachVoiceInput
import com.noop.ui.isDailyNoteQuestion
import com.noop.ui.normJournalKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

private data class LabScreenState(
    val activeTrial: TrialRecord? = null,
    val evidenceLedger: List<EvidenceEntry> = emptyList(),
    val stack: List<StackCompound> = emptyList(),
    val todayDoses: List<DoseEvent> = emptyList(),
    val metabolicLog: MetabolicDayLog? = null,
    val todayPrimaryMetricValue: Double? = null,
    val nutritionSummary: NutritionDaySummary = extractNutritionDaySummary(null, ""),
    val nextTrialNumber: Int = 101,
    val customCompounds: List<PkCompoundSpec> = emptyList(),
    val compoundOverrides: Map<String, PkCompoundOverride> = emptyMap(),
)

internal data class ResolvedTrialPkGuidance(
    val matchedCompound: PkCompoundSpec?,
    val advice: PkTrialAdvice,
    val suggestedWashoutDays: Int,
    val suggestedActiveDays: Int,
    val summaryBadge: String,
)

internal fun resolveTrialCompoundPkAdvice(
    compoundInput: String,
    customCompounds: List<PkCompoundSpec> = emptyList(),
    overrides: Map<String, PkCompoundOverride> = emptyMap(),
    defaultWashoutDays: Int = 7,
): ResolvedTrialPkGuidance {
    val raw = compoundInput.trim()
    val norm = raw.lowercase(Locale.US)
    val snake = norm.replace(Regex("[^a-z0-9]+"), "_").trim('_')
    val matched = if (norm.isEmpty()) {
        null
    } else {
        customCompounds.firstOrNull { spec ->
            spec.id.equals(norm, ignoreCase = true) ||
                spec.id.equals(snake, ignoreCase = true) ||
                spec.name.equals(raw, ignoreCase = true) ||
                spec.aliases.any { it.equals(norm, ignoreCase = true) || it.equals(snake, ignoreCase = true) }
        } ?: PkCompoundCatalog.findByIdOrAlias(norm)
            ?: PkCompoundCatalog.findByIdOrAlias(snake)
            ?: PkCompoundCatalog.ALL.firstOrNull { spec ->
                spec.name.equals(raw, ignoreCase = true) ||
                    (raw.length >= 4 && spec.name.startsWith(raw, ignoreCase = true)) ||
                    (norm == "mg l-threonate" && spec.id == "magnesium_l_threonate")
            }
    }

    val overrideHalfLife = matched?.id?.let { id ->
        overrides[id]?.overrideHalfLifeHours
            ?: overrides.entries.firstOrNull { it.key.equals(id, ignoreCase = true) }?.value?.overrideHalfLifeHours
    }
    val advice = PkEngine.adviseTrialProtocol(
        compoundId = matched?.id ?: raw,
        customSpec = matched,
        overrideHalfLifeHours = overrideHalfLife,
        defaultWashoutDays = defaultWashoutDays,
    )
    val suggestedWashout = advice.recommendedWashoutDays.coerceAtLeast(1)
    val suggestedActive = maxOf(14, advice.steadyStateRampDays ?: 14)
    val ssRamp = advice.steadyStateRampDays
    val summaryBadge = when {
        ssRamp != null && ssRamp >= 14 -> "SS ~${(ssRamp + 3) / 7} wks · Washout ${suggestedWashout}d"
        ssRamp != null -> "SS ${ssRamp}d · Washout ${suggestedWashout}d"
        else -> "Washout ${suggestedWashout}d"
    }
    return ResolvedTrialPkGuidance(
        matchedCompound = matched,
        advice = advice,
        suggestedWashoutDays = suggestedWashout,
        suggestedActiveDays = suggestedActive,
        summaryBadge = summaryBadge,
    )
}

internal fun formatActiveSteadyStateRampNote(
    trial: TrialRecord,
    customCompounds: List<PkCompoundSpec> = emptyList(),
    overrides: Map<String, PkCompoundOverride> = emptyMap(),
): String? {
    if (trial.state != ProtocolState.ACTIVE_STACK) return null
    val guidance = resolveTrialCompoundPkAdvice(
        compoundInput = trial.protocol.compound,
        customCompounds = customCompounds,
        overrides = overrides,
    )
    val rampDays = guidance.advice.steadyStateRampDays ?: return null
    val observed = trial.activeObservations.size
    if (observed >= rampDays) return null
    val remaining = (rampDays - observed).coerceAtLeast(1)
    return if (guidance.advice.isTissueStored) {
        "Tissue saturation ramp · ~${remaining}d to saturation ($observed/${rampDays}d)"
    } else {
        "Steady-state ramp · ~${remaining}d to 95% SS ($observed/${rampDays}d)"
    }
}

internal fun extractPromotableJournalFindings(
    rows: List<JournalImpactRow>,
    limit: Int = 3,
): List<JournalImpactRow> = rows
    .filter {
        it.status == JournalImpactStatus.Ranked &&
            it.effectDelta != null &&
            minOf(it.nYes, it.nNo) >= JournalImpactEngine.MIN_GROUP_SIZE &&
            Nof1ProtocolEngine.primaryMetricForJournalOutcome(it.outcome) != null
    }
    .take(limit.coerceAtLeast(1))

internal fun mergeVoiceDictationNote(existing: String, transcript: String): String {
    val clean = transcript.trim()
    if (clean.isEmpty()) return existing
    val base = existing.trimEnd()
    return if (base.isEmpty()) clean else "$base $clean"
}

/**
 * Pure update for [MetabolicDayLog] after logging a quick meal from `GooseNutritionPanel`:
 * - Always preserves any custom stored `log.bedtimeEpochSec` (falling back to [fallbackBedtimeSec] only when unset).
 * - When persisted in `CoreFood` (`persistedInCoreFood == true`), keeps any later manual override
 *   intact and clears an earlier manual override so `CoreFood` auto-populates the newer meal.
 * - When `CoreFood` is unavailable (`persistedInCoreFood == false`), stores `maxOf(existing, mealEpochSec)`
 *   so logging an earlier meal never rewinds `lastMealEpochSec` backwards.
 */
internal fun applyQuickMealLogToMetabolic(
    log: MetabolicDayLog,
    mealEpochSec: Long,
    persistedInCoreFood: Boolean,
    fallbackBedtimeSec: Long,
): MetabolicDayLog {
    val effectiveBed = log.bedtimeEpochSec ?: fallbackBedtimeSec
    val nextLastMeal = if (persistedInCoreFood) {
        log.lastMealEpochSec?.takeIf { it > mealEpochSec }
    } else {
        maxOf(log.lastMealEpochSec ?: 0L, mealEpochSec)
    }
    val timingEpoch = nextLastMeal ?: mealEpochSec
    val assessed = Pharmacokinetics.classifyMealTiming(timingEpoch, effectiveBed)
    val confs = if (assessed.countsAsConfounder) {
        log.confounders + ConfounderType.LATE_MEAL
    } else {
        log.confounders
    }
    return log.copy(
        lastMealEpochSec = nextLastMeal,
        bedtimeEpochSec = effectiveBed,
        confounders = confs,
    )
}

internal data class TrialProtocolDurationDraft(
    val activeDaysText: String,
    val washoutDaysText: String,
    val activeEditedByUser: Boolean = false,
    val washoutEditedByUser: Boolean = false,
)

internal fun reconcileTrialProtocolDurationDraft(
    current: TrialProtocolDurationDraft,
    guidance: ResolvedTrialPkGuidance,
): TrialProtocolDurationDraft = current.copy(
    activeDaysText = if (current.activeEditedByUser) current.activeDaysText else guidance.suggestedActiveDays.toString(),
    washoutDaysText = if (current.washoutEditedByUser) current.washoutDaysText else guidance.suggestedWashoutDays.toString(),
)

internal fun formatTrialDoseMgLabel(doseMg: Double): String {
    val safe = doseMg.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    val formatted = if (safe >= 10.0) {
        if (abs(safe - safe.roundToInt()) < 1e-6) {
            String.format(Locale.US, "%.0f", safe)
        } else {
            String.format(Locale.US, "%.2f", safe).trimEnd('0').trimEnd('.')
        }
    } else {
        String.format(Locale.US, "%.2f", safe).trimEnd('0').trimEnd('.')
    }
    return "$formatted mg"
}

internal fun formatActiveProtocolHeadline(protocol: com.noop.biohack.FrozenTrialProtocol): String {
    val isBehavioralPromotion = protocol.notes.startsWith("Promoted from Journal Impact:") &&
        protocol.doseMg == 1.0
    return if (isBehavioralPromotion) {
        protocol.compound
    } else {
        "${protocol.compound} · ${formatTrialDoseMgLabel(protocol.doseMg)}"
    }
}

internal fun extractMeasuredPrimaryMetric(
    day: CoreRead.Day?,
    metric: PrimaryMetric?,
): Double? {
    if (day == null) return null
    val raw = when (metric) {
        PrimaryMetric.HRV_MS -> day.hrv
        PrimaryMetric.RHR_BPM -> day.restingHr?.toDouble()
        PrimaryMetric.DEEP_SLEEP_MIN -> day.deepMinutes
        PrimaryMetric.RECOVERY_PCT -> day.charge
        null -> day.hrv
    }
    return raw?.takeIf { it.isFinite() }
}

internal fun applyMetabolicConfounderToggle(
    log: MetabolicDayLog,
    confounder: ConfounderType,
): MetabolicDayLog {
    val next = if (confounder in log.confounders) {
        log.confounders - confounder
    } else {
        log.confounders + confounder
    }
    return log.copy(confounders = next)
}

internal suspend fun applySerializedConfounderToggle(
    mutex: Mutex,
    confounder: ConfounderType,
    readLatest: suspend () -> MetabolicDayLog,
    writeUpdated: suspend (MetabolicDayLog) -> Unit,
): MetabolicDayLog = applySerializedMetabolicMutation(
    mutex = mutex,
    readLatest = readLatest,
    writeUpdated = writeUpdated,
    transform = { log -> applyMetabolicConfounderToggle(log, confounder) },
)

/**
 * Goose N-of-1 Biohack Lab — Layer B Braun / Leica Scientific Instrument Mode:
 * - Hairline phase indicator (`HYPOTHESIS · BASELINE · ACTIVE · WASHOUT · VERDICT`)
 * - Warm Bone primary action CTA (zero neon green pill blobs)
 * - Mono adherence/washout grid, precision caffeine decay & meal cutoff telemetry
 * - Hairline stack & confounder toggles
 * - High-craft Evidence Ledger forest plot with 95% MBB CI whiskers & dashed zero-line
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GooseLabScreen(
    selectedDate: LocalDate,
    onBack: () -> Unit,
    onOpenSailingBiomarkers: () -> Unit,
    onOpenFullFoodEnergy: (() -> Unit)? = null,
    onOpenFullCapture: (() -> Unit)? = null,
    onOpenBodyLoadPk: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val metabolicMutex = remember { Mutex() }
    var refreshTick by remember { mutableIntStateOf(0) }
    var state by remember { mutableStateOf(LabScreenState()) }
    var rankedJournalFindings by remember(selectedDate) { mutableStateOf<List<JournalImpactRow>>(emptyList()) }
    var showNewTrialDialog by remember { mutableStateOf(false) }
    var pendingPromoteFinding by remember { mutableStateOf<JournalImpactRow?>(null) }

    val zone = remember { ZoneId.systemDefault() }
    val dayKey = selectedDate.toString()
    val dayStartSec = remember(selectedDate) { selectedDate.atStartOfDay(zone).toEpochSecond() }
    val dayEndSec = remember(selectedDate) { selectedDate.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L }
    val plannedBedtimeSec = remember(selectedDate) { selectedDate.atTime(23, 0).atZone(zone).toEpochSecond() }

    // Fast day-scoped refresh (BiohackStore + CoreRead.day + CoreFood.day); never re-runs 365d bootstrap on quick taps.
    LaunchedEffect(selectedDate, refreshTick) {
        state = withContext(Dispatchers.IO) {
            val store = BiohackStoreProvider.get(context)
            if (BuildConfig.ENABLE_DEMO) {
                BiohackStoreProvider.seedSyntheticDemoIfEmpty(store, selectedDate)
            } else {
                BiohackStoreProvider.ensureDefaultStack(store)
            }
            val active = store.activeTrial()
            val coreReady = runCatching {
                CoreRead.open(context)
                true
            }.getOrDefault(false)
            val metricVal = if (coreReady) {
                runCatching {
                    val day = CoreRead.day(dayKey)
                    extractMeasuredPrimaryMetric(day, active?.protocol?.primaryMetric)
                }.getOrNull()
            } else null
            val foodDay = if (coreReady) {
                runCatching { CoreFood.day(dayKey) }.getOrNull()
            } else null
            val nutritionSummary = extractNutritionDaySummary(foodDay, dayKey, zone)
            val metabolic = metabolicMutex.withLock { store.metabolicLog(dayKey) }
            LabScreenState(
                activeTrial = active,
                evidenceLedger = store.listEvidence(),
                stack = store.listStack(),
                todayDoses = store.dosesForWindow(dayStartSec, dayEndSec),
                metabolicLog = metabolic,
                todayPrimaryMetricValue = metricVal,
                nutritionSummary = nutritionSummary,
                nextTrialNumber = BiohackTrialStoreOps.nextTrialNumber(store),
                customCompounds = store.listCustomCompounds(),
                compoundOverrides = store.listCompoundOverrides().associateBy { it.compoundId },
            )
        }
    }

    // Dedicated date-scoped 365-day journal candidate evaluation so metabolic quick-taps stay instant.
    LaunchedEffect(selectedDate) {
        rankedJournalFindings = withContext(Dispatchers.IO) {
            val coreReady = runCatching {
                CoreRead.open(context)
                true
            }.getOrDefault(false)
            if (!coreReady) return@withContext emptyList()
            runCatching {
                val startDate = selectedDate.minusDays(364)
                val priorDate = startDate.minusDays(1)
                val fromKey = startDate.toString()
                val journalEntries = CoreJournal.day(fromKey, dayKey).orEmpty()
                if (journalEntries.isEmpty()) {
                    emptyList()
                } else {
                    val behaviorRows = journalEntries
                        .filterNot { isDailyNoteQuestion(it.question) }
                        .mapNotNull { e ->
                            runCatching { LocalDate.parse(e.day) }.getOrNull()?.let { d ->
                                JournalBehaviorRow(d, normJournalKey(e.question), e.answeredYes, e.question.trim())
                            }
                        }
                    fun readSeriesMap(metric: CoreRead.Metric, from: LocalDate, to: LocalDate): Map<LocalDate, Double> =
                        CoreRead.series(metric, from.toString(), to.toString()).mapNotNull { pt ->
                            runCatching { LocalDate.parse(pt.day) }.getOrNull()?.let { it to pt.value }
                        }.toMap()
                    val hrv = readSeriesMap(CoreRead.Metric.Hrv, priorDate, selectedDate)
                    val sleep = readSeriesMap(CoreRead.Metric.SleepMinutes, priorDate, selectedDate)
                    val rhr = readSeriesMap(CoreRead.Metric.RestingHr, priorDate, selectedDate)
                    // Evaluate only exact endpoints that map onto N-of-1 PrimaryMetric (never mis-map total sleep to deep sleep).
                    val outcomes = mapOf(
                        "Recovery %" to readSeriesMap(CoreRead.Metric.Charge, startDate, selectedDate),
                        "HRV (ms)" to hrv.filterKeys { it >= startDate },
                        "Resting HR" to rhr.filterKeys { it >= startDate },
                    )
                    val provByDay = CoreChargeProvenance.forRange(fromKey, dayKey).orEmpty().associateBy { it.day }
                    val userLoggedFever = behaviorRows
                        .filter {
                            it.answeredYes == true && (
                                it.canonical.contains("fever") ||
                                    it.canonical.contains("sick") ||
                                    it.canonical.contains("illness")
                                )
                        }
                        .map { it.date }
                        .toSet()
                    val feverDays = buildSet {
                        addAll(userLoggedFever)
                        for ((dayStr, prov) in provByDay) {
                            val d = runCatching { LocalDate.parse(dayStr) }.getOrNull() ?: continue
                            if (GooseChargeProvenanceText.isFeverConfoundedDay(prov, null)) add(d)
                        }
                    }
                    val evaluated = JournalImpactEngine.evaluate(
                        outcomesByName = outcomes,
                        journalRows = behaviorRows,
                        feverDays = feverDays,
                        covariates = mapOf(
                            JournalCovariate.Hrv to hrv,
                            JournalCovariate.SleepMinutes to sleep,
                            JournalCovariate.RestingHr to rhr,
                        ),
                    )
                    extractPromotableJournalFindings(evaluated, limit = 3)
                }
            }.getOrDefault(emptyList())
        }
    }

    val resolvedMealTiming = remember(
        state.nutritionSummary.latestMealEpochSec,
        state.metabolicLog,
        plannedBedtimeSec,
    ) {
        val bedSec = state.metabolicLog?.bedtimeEpochSec ?: plannedBedtimeSec
        Pharmacokinetics.resolveMealTiming(
            foodLogLastMealEpochSec = state.nutritionSummary.latestMealEpochSec,
            manualOverrideEpochSec = state.metabolicLog?.lastMealEpochSec,
            bedtimeEpochSec = bedSec,
            rhrNadirOffsetHours = state.metabolicLog?.rhrNadirOffsetHours,
        )
    }
    val mealAssessment = resolvedMealTiming?.assessment

    fun promoteFindingToTrial(finding: JournalImpactRow) {
        val nowSec = Instant.now().epochSecond
        scope.launch(Dispatchers.IO) {
            val store = BiohackStoreProvider.get(context)
            val activated = runCatching {
                BiohackTrialStoreOps.activateNewTrial(store, nowSec) { trialId, hypothesisId ->
                    Nof1ProtocolEngine.promoteFromJournalImpact(
                        finding = finding,
                        trialId = trialId,
                        hypothesisId = hypothesisId,
                        frozenAtEpochSec = nowSec,
                    )
                }
            }.getOrNull()
            if (activated != null) {
                withContext(Dispatchers.Main) { refreshTick++ }
            }
        }
    }

    fun mutateMetabolic(transform: (MetabolicDayLog) -> MetabolicDayLog) {
        scope.launch(Dispatchers.IO) {
            val updated = applySerializedMetabolicMutation(
                mutex = metabolicMutex,
                readLatest = {
                    val s = BiohackStoreProvider.get(context)
                    s.metabolicLog(dayKey) ?: MetabolicDayLog(date = dayKey, bedtimeEpochSec = plannedBedtimeSec)
                },
                writeUpdated = { next ->
                    BiohackStoreProvider.get(context).saveMetabolicLog(next)
                },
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
                readLatest = {
                    val s = BiohackStoreProvider.get(context)
                    s.metabolicLog(dayKey) ?: MetabolicDayLog(date = dayKey, bedtimeEpochSec = plannedBedtimeSec)
                },
                writeUpdated = { next ->
                    BiohackStoreProvider.get(context).saveMetabolicLog(next)
                },
            )
            withContext(Dispatchers.Main) {
                state = state.copy(metabolicLog = updated)
                refreshTick++
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(GooseTheme.tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "N-of-1 Lab",
            subtitle = "30D DETRENDED · 95% CI",
            onBack = onBack,
            instrumentMode = true,
            trailing = {
                TextButton(
                    onClick = { showNewTrialDialog = true },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, tint = GooseColors.Bone, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(3.dp))
                    Text("NEW", style = GooseType.MonoLabel.copy(color = GooseColors.Bone))
                }
            },
        )

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
            // 1. Active Protocol Panel
            GooseInstrumentPanel(
                title = "ACTIVE PROTOCOL",
                trailing = state.activeTrial?.protocol?.let { "${it.trialId} · ${it.hypothesisId}" } ?: "IDLE",
                trailingColor = if (state.activeTrial != null) GooseColors.LabActive else GooseColors.Tertiary,
            ) {
                ActiveProtocolInstrumentBody(
                    trial = state.activeTrial,
                    todayDate = dayKey,
                    todayMetricValue = state.todayPrimaryMetricValue,
                    todayConfounders = state.metabolicLog?.confounders.orEmpty(),
                    customCompounds = state.customCompounds,
                    compoundOverrides = state.compoundOverrides,
                    onLogDoseToday = { trial, taken ->
                        val metricVal = state.todayPrimaryMetricValue?.takeIf { it.isFinite() }
                            ?: return@ActiveProtocolInstrumentBody
                        scope.launch(Dispatchers.IO) {
                            val store = BiohackStoreProvider.get(context)
                            val confs = metabolicMutex.withLock {
                                store.metabolicLog(dayKey)?.confounders.orEmpty()
                            }
                            val updated = Nof1ProtocolEngine.recordObservation(
                                trial,
                                DailyTrialObservation(dayKey, metricVal, doseTaken = taken, confounders = confs),
                            )
                            store.saveTrial(updated)
                            withContext(Dispatchers.Main) { refreshTick++ }
                        }
                    },
                    onAdvanceState = { trial ->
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
                                        trial = trial,
                                        evidenceId = "E-${BiohackTrialStoreOps.nextTrialNumber(store)}",
                                        nowSec = nowSec,
                                    )
                                    else -> trial
                                }
                            }.getOrNull()
                            if (next != null) {
                                store.saveTrial(next)
                                withContext(Dispatchers.Main) { refreshTick++ }
                            }
                        }
                    },
                    onCreateNew = { showNewTrialDialog = true },
                )
            }

            Spacer(Modifier.height(10.dp))

            // 2. Today's Stack & Metabolic Timing Panel
            val activeCompound = state.activeTrial?.protocol?.compound
            val displayStack = remember(state.stack, activeCompound) {
                if (activeCompound.isNullOrBlank()) state.stack
                else state.stack.filterNot { it.name.equals(activeCompound, ignoreCase = true) }
            }
            val allLabSpecs = remember(context, state.customCompounds) {
                resolveAllLabCompoundSpecs(PkCatalogRegistry.loadAll(context), state.customCompounds)
            }
            var labStackUndoReceipt by remember(dayKey) { mutableStateOf<UndoableCommitReceipt?>(null) }
            GooseInstrumentPanel(
                title = "STACK & METABOLIC TIMING",
                trailing = "${state.todayDoses.size} DOSES",
            ) {
                // Unit-aware stack chips with wall-clock retro timestamps & 5s UNDO
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    displayStack.forEach { item ->
                        val spec = remember(item, allLabSpecs) {
                            PkStackBundleResolver.resolveSpecForStackCompound(item, allLabSpecs)
                        }
                        val takenCount = state.todayDoses.count {
                            it.compoundId.equals(item.id, ignoreCase = true) ||
                                it.compoundId.equals(spec.id, ignoreCase = true)
                        }
                        val active = takenCount > 0
                        Box(
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .goosePressable(pressedScale = 0.96f) {
                                    val nowSec = resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone)
                                    val qty = PkStackBundleResolver.resolveStackQuantity(item, spec)
                                    val staged = StagedIntakeItem.Dose(
                                        key = "dose:lab:${spec.id}",
                                        compoundSpec = spec,
                                        label = formatPkChipLabel(spec),
                                        quantity = qty,
                                        note = item.timingLabel,
                                    )
                                    scope.launch {
                                        val receipt = withContext(Dispatchers.IO) {
                                            runCatchingCancellable {
                                                IntakeCommitExecutor.commit(
                                                    items = listOf(staged),
                                                    takenAtEpochSec = nowSec,
                                                    dayKey = dayKey,
                                                    mealSlot = null,
                                                    biohackStore = BiohackStoreProvider.get(context),
                                                    foodBackend = CoreFoodIntakeBackend(context.applicationContext),
                                                    zone = zone,
                                                )
                                            }.getOrNull()
                                        }
                                        if (receipt != null) {
                                            if (receipt.dayKey == dayKey) {
                                                labStackUndoReceipt = receipt
                                            }
                                            CoreReaderState.noteDataChanged()
                                            refreshTick++
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (active) GooseColors.SlabElevated else Color.Transparent)
                                    .border(
                                        0.5.dp,
                                        if (active) GooseColors.LabActive.copy(alpha = 0.65f) else GooseColors.GridRule,
                                        RoundedCornerShape(6.dp),
                                    )
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                if (active) {
                                    Icon(
                                        Icons.Rounded.Check,
                                        contentDescription = null,
                                        tint = GooseColors.LabActive,
                                        modifier = Modifier.size(13.dp),
                                    )
                                }
                                Text(
                                    text = if (takenCount > 1) "${item.name} ×$takenCount" else item.name,
                                    style = GooseType.MonoCaption.copy(
                                        color = if (active) GooseColors.Bone else GooseColors.Muted,
                                        fontSize = 11.sp,
                                    ),
                                )
                            }
                        }
                    }
                }

                val activeLabUndo = resolveActiveDayUndoReceipt(labStackUndoReceipt, dayKey)
                if (activeLabUndo != null) {
                    var labUndoing by remember(activeLabUndo.receiptId) { mutableStateOf(false) }
                    Spacer(Modifier.height(10.dp))
                    IntakeUndoSnackbar(
                        receipt = activeLabUndo,
                        undoInFlight = labUndoing,
                        onUndo = {
                            if (labUndoing) return@IntakeUndoSnackbar
                            labUndoing = true
                            scope.launch {
                                val res = runCatchingCancellable { activeLabUndo.undo() }.getOrNull()
                                if (res is IntakeUndoResult.Undone) {
                                    CoreReaderState.noteDataChanged()
                                    refreshTick++
                                }
                                labStackUndoReceipt = null
                            }
                        },
                        onExpired = { labStackUndoReceipt = null },
                    )
                }

                Spacer(Modifier.height(14.dp))
                GooseHairlineDivider()
                Spacer(Modifier.height(12.dp))

                // Last-meal-to-bedtime timer (auto-populated from CoreFood with manual override)
                val mealColor = when (mealAssessment?.classification) {
                    MealTimingClass.OPTIMAL_FASTED -> GooseColors.RecoveryHigh
                    MealTimingClass.BORDERLINE -> GooseColors.RecoveryMed
                    MealTimingClass.LATE_MEAL -> GooseColors.Warning
                    null -> GooseColors.Tertiary
                }
                val mealSourceTag = resolvedMealTiming?.source?.label
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (mealSourceTag != null) "LAST MEAL TO BEDTIME · $mealSourceTag" else "LAST MEAL TO BEDTIME",
                            style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = GooseColors.Tertiary),
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = mealAssessment?.let {
                                "${String.format(Locale.US, "%.1fh", it.lastMealToBedtimeHours.coerceAtLeast(0.0))} · ${it.classification.label}"
                            } ?: "Not logged",
                            style = GooseType.MonoValue.copy(color = if (mealAssessment != null) mealColor else GooseColors.Muted),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (state.metabolicLog?.lastMealEpochSec != null && state.nutritionSummary.latestMealEpochSec != null) {
                            HairlineMonoAction("AUTO") {
                                mutateMetabolic { it.copy(lastMealEpochSec = null) }
                            }
                        }
                        HairlineMonoAction("7 PM") {
                            val t = selectedDate.atTime(19, 0).atZone(zone).toEpochSecond()
                            mutateMetabolic { log ->
                                val effectiveBed = log.bedtimeEpochSec ?: plannedBedtimeSec
                                log.copy(lastMealEpochSec = t, bedtimeEpochSec = effectiveBed)
                            }
                        }
                        HairlineMonoAction("NOW") {
                            val now = resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone)
                            mutateMetabolic { log ->
                                val effectiveBed = log.bedtimeEpochSec ?: plannedBedtimeSec
                                val assessed = Pharmacokinetics.classifyMealTiming(now, effectiveBed)
                                val confs = if (assessed.countsAsConfounder) log.confounders + ConfounderType.LATE_MEAL else log.confounders
                                log.copy(lastMealEpochSec = now, bedtimeEpochSec = effectiveBed, confounders = confs)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                GooseHairlineDivider()
                Spacer(Modifier.height(12.dp))

                // Electrolytes quick-log
                val sodiumLogged = state.metabolicLog?.electrolytesMg ?: 0.0
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("ELECTROLYTES (Na+)", style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = GooseColors.Tertiary))
                        Spacer(Modifier.height(3.dp))
                        Text("${"%.0f".format(sodiumLogged)} mg", style = GooseType.MonoValue)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        HairlineMonoAction("+500") {
                            mutateMetabolic { it.copy(electrolytesMg = it.electrolytesMg + 500.0) }
                        }
                        HairlineMonoAction("+1000") {
                            mutateMetabolic { it.copy(electrolytesMg = it.electrolytesMg + 1000.0) }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                GooseHairlineDivider()
                Spacer(Modifier.height(12.dp))

                // Confounder guard tappable hairline pill chips
                Text("CONFOUNDER GUARDS", style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = GooseColors.Tertiary))
                Spacer(Modifier.height(8.dp))
                val activeConfounders = state.metabolicLog?.confounders.orEmpty()
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(
                        ConfounderType.ALCOHOL,
                        ConfounderType.LATE_MEAL,
                        ConfounderType.EXTREME_STRAIN,
                        ConfounderType.FEVER,
                    ).forEach { c ->
                        val flagged = c in activeConfounders
                        Box(
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .goosePressable(pressedScale = 0.96f, role = Role.Button) {
                                    toggleConfounder(c)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (flagged) GooseColors.Warning.copy(alpha = 0.14f) else GooseColors.Slab)
                                    .border(
                                        0.5.dp,
                                        if (flagged) GooseColors.Warning.copy(alpha = 0.7f) else GooseColors.GridRule,
                                        RoundedCornerShape(8.dp),
                                    )
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(if (flagged) GooseColors.Warning else GooseColors.Tertiary),
                                )
                                Text(
                                    text = c.label.uppercase(),
                                    style = GooseType.MonoCaption.copy(
                                        color = if (flagged) GooseColors.Warning else GooseColors.Muted,
                                        fontSize = 11.sp,
                                    ),
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                GooseHairlineDivider()
                Spacer(Modifier.height(12.dp))

                // Quick stack / confounder note with optional on-device-only voice dictation
                StackConfounderNoteInput(
                    dayKey = dayKey,
                    persistedNote = state.metabolicLog?.notes.orEmpty(),
                    onSaveNote = { nextNote ->
                        mutateMetabolic { it.copy(notes = nextNote.trim()) }
                    },
                )

                if (onOpenBodyLoadPk != null) {
                    Spacer(Modifier.height(12.dp))
                    GooseHairlineDivider()
                    Spacer(Modifier.height(4.dp))
                    GooseHairlineRow(
                        title = "Body Load & Accumulation",
                        subtitle = "24h systemic curve, 30d–90d overlay & PK ledger",
                        leadingDotColor = GooseTheme.tokens.signalLabActive,
                        onClick = onOpenBodyLoadPk,
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            // 2b. Native Nutrition & Meal Timing Panel (backed by CoreFood.kt)
            GooseNutritionPanel(
                selectedDate = selectedDate,
                summary = state.nutritionSummary,
                resolvedMealTiming = resolvedMealTiming,
                zone = zone,
                onOpenFullFoodEnergy = onOpenFullFoodEnergy,
                onOpenFullCapture = onOpenFullCapture,
            )

            Spacer(Modifier.height(10.dp))

            // 2c. Ranked Journal Impact Candidates -> One-Tap Promote to Frozen N-of-1 Trial
            GooseInstrumentPanel(
                title = "JOURNAL CANDIDATES · PROMOTE",
                trailing = "${rankedJournalFindings.size} RANKED",
                trailingColor = if (rankedJournalFindings.isNotEmpty()) GooseTheme.tokens.signalLabActive else GooseTheme.tokens.contentTertiary,
            ) {
                if (rankedJournalFindings.isEmpty()) {
                    GooseStatusStrip(
                        title = "No ranked journal findings",
                        detail = "Requires >=${JournalImpactEngine.MIN_GROUP_SIZE} Yes and >=${JournalImpactEngine.MIN_GROUP_SIZE} No days",
                    )
                } else {
                    rankedJournalFindings.forEachIndexed { idx, finding ->
                        JournalPromoteCandidateRow(
                            finding = finding,
                            onPromote = {
                                if (state.activeTrial == null) {
                                    promoteFindingToTrial(finding)
                                } else {
                                    pendingPromoteFinding = finding
                                }
                            },
                        )
                        if (idx < rankedJournalFindings.lastIndex) {
                            Spacer(Modifier.height(10.dp))
                            GooseHairlineDivider()
                            Spacer(Modifier.height(10.dp))
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // 3. Evidence Ledger Forest Plot (95% CI)
            GooseInstrumentPanel(
                title = "EVIDENCE LEDGER · 95% CI",
                trailing = "${state.evidenceLedger.size} ARCHIVED",
            ) {
                if (state.evidenceLedger.isEmpty()) {
                    GooseStatusStrip(
                        title = "No archived verdicts yet",
                        detail = "Completed, negative & confounded trials log 95% CI here",
                    )
                } else {
                    state.evidenceLedger.forEachIndexed { idx, entry ->
                        ForestPlotEvidenceRow(entry = entry)
                        if (idx < state.evidenceLedger.lastIndex) {
                            Spacer(Modifier.height(12.dp))
                            GooseHairlineDivider()
                            Spacer(Modifier.height(12.dp))
                        }
                    }
                }
            }

            // Cross-link to Sailing & Biomarkers (monochrome icon)
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                GooseHairlineRow(
                    icon = Icons.Rounded.Sailing,
                    iconTint = GooseColors.Muted,
                    title = "Sailing & Biomarkers",
                    subtitle = "Cardiac drift, tack bursts & bloodwork",
                    onClick = onOpenSailingBiomarkers,
                )
            }

            Spacer(Modifier.height(32.dp))
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }

    if (showNewTrialDialog) {
        NewTrialProtocolDialog(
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

    val confirmPromote = pendingPromoteFinding
    if (confirmPromote != null) {
        val tokens = GooseTheme.tokens
        val metric = Nof1ProtocolEngine.primaryMetricForJournalOutcome(confirmPromote.outcome) ?: PrimaryMetric.HRV_MS
        val delta = confirmPromote.effectDelta ?: 0.0
        val sign = if (delta >= 0.0) "+" else ""
        AlertDialog(
            onDismissRequest = { pendingPromoteFinding = null },
            containerColor = tokens.surfaceSlab,
            titleContentColor = tokens.contentPrimary,
            textContentColor = tokens.contentSecondary,
            title = { Text("Freeze Promoted Trial", style = GooseType.CardTitle) },
            text = {
                Text(
                    text = "${confirmPromote.displayName} → ${metric.displayName} ($sign${String.format(Locale.US, "%.1f", delta)} ${metric.unit}, n=${confirmPromote.nYes}/${confirmPromote.nNo}). Replaces active ${state.activeTrial?.protocol?.trialId ?: "protocol"}.",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
            },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GooseGhostButton(
                        text = "Cancel",
                        onClick = { pendingPromoteFinding = null },
                        modifier = Modifier.weight(1f),
                    )
                    GoosePrimaryButton(
                        text = "Promote",
                        onClick = {
                            pendingPromoteFinding = null
                            promoteFindingToTrial(confirmPromote)
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            },
        )
    }
}

@Composable
private fun StackConfounderNoteInput(
    dayKey: String,
    persistedNote: String,
    onSaveNote: (String) -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    var draft by remember(dayKey, persistedNote) { mutableStateOf(persistedNote) }
    var dictationBase by remember(dayKey, persistedNote) { mutableStateOf(persistedNote) }
    var isRecording by remember { mutableStateOf(false) }
    var voiceStatus by remember { mutableStateOf<String?>(null) }
    val latestDictationBase by rememberUpdatedState(dictationBase)
    val latestPersistedNote by rememberUpdatedState(persistedNote)
    val latestOnSave by rememberUpdatedState(onSaveNote)

    val voiceInput = remember(context) {
        CoachVoiceInput(
            context = context,
            onPartial = { partial ->
                if (partial.isNotBlank()) {
                    draft = mergeVoiceDictationNote(latestDictationBase, partial)
                }
            },
            onFinal = { finalText ->
                isRecording = false
                val merged = mergeVoiceDictationNote(latestDictationBase, finalText)
                draft = merged
                if (merged.trim() != latestPersistedNote.trim()) {
                    latestOnSave(merged)
                }
            },
            onError = { err ->
                isRecording = false
                voiceStatus = err
            },
        )
    }
    DisposableEffect(voiceInput) {
        onDispose { voiceInput.destroy() }
    }
    val voiceAvailable = remember(voiceInput) {
        runCatching { voiceInput.isAvailable() }.getOrDefault(false)
    }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            voiceStatus = null
            dictationBase = draft
            voiceInput.start()
            isRecording = voiceInput.recording()
        } else {
            voiceStatus = "Microphone permission required"
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "STACK / CONFOUNDER NOTE",
                style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
            )
            if (isRecording) {
                Text(
                    text = "LISTENING (ON-DEVICE)",
                    style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.signalLabActive),
                )
            } else if (draft.trim() != persistedNote.trim()) {
                HairlineMonoAction("SAVE") {
                    onSaveNote(draft)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = {
                    Text(
                        text = "Dose timing, travel, meal notes",
                        style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    )
                },
                textStyle = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                singleLine = true,
                shape = RoundedCornerShape(8.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = tokens.contentPrimary,
                    unfocusedTextColor = tokens.contentPrimary,
                    focusedBorderColor = tokens.contentPrimary,
                    unfocusedBorderColor = tokens.borderGridRule,
                    cursorColor = tokens.contentPrimary,
                    focusedContainerColor = tokens.surfaceInstrument,
                    unfocusedContainerColor = tokens.surfaceInstrument,
                ),
                modifier = Modifier.weight(1f),
            )
            if (voiceAvailable) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (isRecording) tokens.signalLabActive.copy(alpha = 0.16f) else tokens.surfaceElevated)
                        .border(
                            0.5.dp,
                            if (isRecording) tokens.signalLabActive else tokens.borderGridRule,
                            RoundedCornerShape(8.dp),
                        )
                        .goosePressable(pressedScale = 0.95f) {
                            voiceStatus = null
                            if (isRecording) {
                                voiceInput.stop()
                                isRecording = false
                            } else if (voiceInput.isPermissionGranted()) {
                                dictationBase = draft
                                voiceInput.start()
                                isRecording = voiceInput.recording()
                            } else {
                                permLauncher.launch(voiceInput.requiredPermission)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (isRecording) Icons.Rounded.GraphicEq else Icons.Rounded.Mic,
                        contentDescription = if (isRecording) "Stop voice dictation" else "On-device voice note",
                        tint = if (isRecording) tokens.signalLabActive else tokens.contentPrimary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        val statusMsg = voiceStatus
        if (!statusMsg.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = statusMsg,
                style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.signalWarning),
            )
        }
    }
}

@Composable
private fun JournalPromoteCandidateRow(
    finding: JournalImpactRow,
    onPromote: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val delta = finding.effectDelta ?: return
    val metric = Nof1ProtocolEngine.primaryMetricForJournalOutcome(finding.outcome) ?: PrimaryMetric.HRV_MS
    val sign = if (delta >= 0.0) "+" else ""
    val accent = when {
        finding.fdrSignificant -> tokens.signalRecoveryHigh
        finding.excludesZero -> tokens.signalLabActive
        else -> tokens.contentSecondary
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(accent))
                Text(
                    text = "${finding.displayName} · ${finding.outcome}",
                    style = GooseType.CardTitle.copy(fontSize = 13.sp, color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(2.dp))
            val ciText = if (finding.ciLow != null && finding.ciHigh != null) {
                " [${String.format(Locale.US, "%.1f", finding.ciLow)}, ${String.format(Locale.US, "%.1f", finding.ciHigh)}]"
            } else ""
            Text(
                text = "Δ $sign${String.format(Locale.US, "%.1f", delta)} ${metric.unit}$ciText · lag +${finding.lagDays}d · n=${finding.nYes}/${finding.nNo}",
                style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = accent),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        HairlineMonoAction("PROMOTE", onClick = onPromote)
    }
}

@Composable
private fun ActiveProtocolInstrumentBody(
    trial: TrialRecord?,
    todayDate: String,
    todayMetricValue: Double?,
    todayConfounders: Set<ConfounderType>,
    customCompounds: List<PkCompoundSpec> = emptyList(),
    compoundOverrides: Map<String, PkCompoundOverride> = emptyMap(),
    onLogDoseToday: (TrialRecord, Boolean) -> Unit,
    onAdvanceState: (TrialRecord) -> Unit,
    onCreateNew: () -> Unit,
) {
    val steps = listOf("HYPOTHESIS", "BASELINE", "ACTIVE", "WASHOUT", "VERDICT")
    if (trial == null) {
        GooseStatusStrip(
            title = "No active N-of-1 protocol",
            detail = "Freeze a hypothesis, primary endpoint & 7d washout",
            actionLabel = "FREEZE",
            onAction = onCreateNew,
        )
        return
    }

    // Hairline Phase Stepper (HYPOTHESIS · BASELINE · ACTIVE · WASHOUT · VERDICT)
    // Completed steps show subtle emerald check prefix with NO underline; only the active step is underlined.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        steps.forEachIndexed { idx, label ->
            val isCurrent = idx == trial.state.stepperIndex
            val isDone = idx < trial.state.stepperIndex
            val color = when {
                isCurrent -> GooseTheme.tokens.contentPrimary
                isDone -> GooseTheme.tokens.signalLabActive
                else -> GooseTheme.tokens.contentTertiary
            }
            Column(
                modifier = Modifier.width(IntrinsicSize.Max),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = if (isDone) "✓ $label" else label,
                    style = GooseType.MonoLabel.copy(
                        fontSize = 9.sp,
                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                        color = color,
                    ),
                    maxLines = 1,
                )
                Spacer(Modifier.height(4.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.5.dp)
                        .background(if (isCurrent) GooseTheme.tokens.contentPrimary else Color.Transparent),
                )
            }
        }
    }

    Spacer(Modifier.height(14.dp))
    Text(
        text = formatActiveProtocolHeadline(trial.protocol),
        style = GooseType.EditorialTitle.copy(fontSize = 17.sp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
    Spacer(Modifier.height(2.dp))
    Text(
        text = "${trial.protocol.timingRule} · Primary: ${trial.protocol.primaryMetric.displayName}",
        style = GooseType.MonoCaption.copy(color = GooseColors.Muted),
    )
    Spacer(Modifier.height(4.dp))
    Text(
        text = trial.protocol.competingHypothesis,
        style = GooseType.MonoCaption.copy(fontSize = 10.sp),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )

    Spacer(Modifier.height(14.dp))
    GooseHairlineDivider()
    // 4-Column Mono Adherence / Washout Strip
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
    ) {
        LabStatCell("BASE", "${trial.baselineObservations.size}/${trial.protocol.baselineDaysRequired}d", Modifier.weight(1f))
        Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(GooseColors.Hairline))
        LabStatCell("ACTIVE", "${trial.activeObservations.size}/${trial.protocol.activeDaysRequired}d", Modifier.weight(1f))
        Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(GooseColors.Hairline))
        LabStatCell("ADHERENCE", "${"%.0f".format(trial.adherencePct)}%", Modifier.weight(1.25f))
        Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(GooseColors.Hairline))
        LabStatCell("WASH", "${trial.consecutiveCleanWashoutDays}/${trial.protocol.washoutDays}d", Modifier.weight(1f))
    }
    GooseHairlineDivider()

    // Compact active-phase completion micro-tick rail
    val activeProgress = computeActivePhaseProgress(
        activeObservations = trial.activeObservations.size,
        requiredDays = trial.protocol.activeDaysRequired,
    )
    Spacer(Modifier.height(10.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "ACTIVE PHASE PROGRESS",
            style = GooseType.MonoLabel.copy(fontSize = 8.5.sp, color = GooseTheme.tokens.contentTertiary),
        )
        Text(
            text = "${trial.activeObservations.size}/${trial.protocol.activeDaysRequired}d · ${(activeProgress * 100f).roundToInt()}%",
            style = GooseType.MonoCaption.copy(
                fontSize = 10.sp,
                color = if (activeProgress >= 1f) GooseTheme.tokens.signalRecoveryHigh else GooseTheme.tokens.signalLabActive,
            ),
        )
    }
    Spacer(Modifier.height(6.dp))
    GooseMicroTickBar(
        fraction = activeProgress,
        accent = if (activeProgress >= 1f) GooseTheme.tokens.signalRecoveryHigh else GooseTheme.tokens.signalLabActive,
        segments = trial.protocol.activeDaysRequired.coerceIn(7, 21),
        height = 8.dp,
    )
    val steadyStateRampNote = remember(trial, customCompounds, compoundOverrides) {
        formatActiveSteadyStateRampNote(trial, customCompounds, compoundOverrides)
    }
    if (steadyStateRampNote != null) {
        Spacer(Modifier.height(6.dp))
        Text(
            text = steadyStateRampNote,
            style = GooseType.MonoCaption.copy(color = GooseTheme.tokens.signalLabActive),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }

    Spacer(Modifier.height(14.dp))
    val hasMeasuredMetric = todayMetricValue != null && todayMetricValue.isFinite()
    val tokens = GooseTheme.tokens
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (trial.state == ProtocolState.BASELINE_GATE ||
            trial.state == ProtocolState.ACTIVE_STACK ||
            trial.state == ProtocolState.WASHOUT
        ) {
            val doseLabel = when (trial.state) {
                ProtocolState.ACTIVE_STACK -> "Log Taken"
                ProtocolState.WASHOUT -> "Log Clean Day"
                else -> "Log Baseline"
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (hasMeasuredMetric) tokens.surfaceElevated else tokens.surfaceSlab)
                    .border(
                        1.dp,
                        if (hasMeasuredMetric) tokens.signalLabActive else tokens.borderGridRule,
                        RoundedCornerShape(10.dp),
                    )
                    .goosePressable(enabled = hasMeasuredMetric, pressedScale = 0.97f) {
                        onLogDoseToday(trial, trial.state == ProtocolState.ACTIVE_STACK)
                    }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = doseLabel,
                    style = GooseType.TabularSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        color = if (hasMeasuredMetric) tokens.contentPrimary else tokens.contentTertiary,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val canAdvance = when (trial.state) {
            ProtocolState.HYPOTHESIS -> true
            ProtocolState.BASELINE_GATE -> trial.canAdvanceFromBaseline
            ProtocolState.ACTIVE_STACK -> trial.canAdvanceFromActive
            ProtocolState.WASHOUT -> trial.canAdvanceFromWashout
            ProtocolState.VERDICT_AUDIT -> true
            else -> false
        }
        if (canAdvance) {
            GooseGhostButton(
                text = if (trial.state == ProtocolState.VERDICT_AUDIT) "Audit Verdict" else "Advance Phase",
                onClick = { onAdvanceState(trial) },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            )
        }
    }

    Spacer(Modifier.height(10.dp))
    if (hasMeasuredMetric) {
        val measured = todayMetricValue!!
        val formattedVal = when (trial.protocol.primaryMetric) {
            PrimaryMetric.HRV_MS, PrimaryMetric.RHR_BPM, PrimaryMetric.RECOVERY_PCT ->
                String.format(Locale.US, "%.0f", measured)
            else -> String.format(Locale.US, "%.1f", measured)
        }
        val metricUnit = trial.protocol.primaryMetric.unit
        val metricSuffix = if (metricUnit == "%") "%" else " $metricUnit"
        Text(
            text = buildString {
                append("$todayDate · ${trial.protocol.primaryMetric.displayName}: $formattedVal$metricSuffix")
                if (todayConfounders.isNotEmpty()) {
                    append(" · Confounders: ${todayConfounders.joinToString { it.label }}")
                }
            },
            style = GooseType.MonoCaption.copy(fontSize = 10.sp),
        )
    } else {
        Text(
            text = buildString {
                append("Awaiting today's measured ${trial.protocol.primaryMetric.displayName}")
                if (todayConfounders.isNotEmpty()) {
                    append(" · Confounders: ${todayConfounders.joinToString { it.label }}")
                }
            },
            style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
        )
    }
}

@Composable
private fun LabStatCell(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(vertical = 10.dp, horizontal = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(
                fontSize = 8.5.sp,
                letterSpacing = 0.7.sp,
                color = GooseTheme.tokens.contentTertiary,
            ),
            maxLines = 1,
        )
        Spacer(Modifier.height(4.dp))
        Text(value, style = GooseType.MonoValue.copy(fontSize = 13.sp), maxLines = 1)
    }
}

@Composable
private fun HairlineMonoAction(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .widthIn(min = 48.dp)
            .goosePressable(pressedScale = 0.95f, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .border(0.5.dp, GooseColors.GridRule, RoundedCornerShape(6.dp))
                .padding(horizontal = 9.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(text, style = GooseType.MonoLabel.copy(color = GooseColors.Bone, fontSize = 10.sp))
        }
    }
}

@Composable
private fun ForestPlotEvidenceRow(entry: EvidenceEntry) {
    val verdictColor = when (entry.verdict) {
        ProtocolState.CONFIRMED -> GooseColors.RecoveryHigh
        ProtocolState.NEGATIVE -> GooseColors.Muted
        ProtocolState.CONFOUNDED -> GooseColors.Warning
        else -> GooseColors.RecoveryMed
    }
    val ef = entry.effect
    val maxMag = max(
        max(abs(ef.ciLower95), abs(ef.ciUpper95)),
        ef.practicalThreshold * 2.0,
    ).coerceAtLeast(1.0)

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${entry.compound} · ${entry.primaryMetric.displayName}",
                    style = GooseType.CardTitle.copy(fontSize = 14.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${entry.evidenceId} / ${entry.trialId} · ADHERENCE ${"%.0f".format(entry.adherencePct)}%",
                    style = GooseType.MonoCaption.copy(fontSize = 10.sp),
                )
            }
            Spacer(Modifier.width(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(verdictColor))
                Text(
                    text = entry.verdict.label.uppercase(),
                    style = GooseType.MonoLabel.copy(color = verdictColor, fontSize = 10.sp),
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // Crisp Forest-Plot 95% CI whisker around dashed zero-line + ±practicalThreshold band + −X / 0 / +X bounds
        val tokens = GooseTheme.tokens
        val textMeasurer = rememberTextMeasurer()
        val axisLabelStyle = GooseType.MonoCaption.copy(fontSize = 9.sp, color = tokens.contentTertiary)
        val axisBound = maxMag * 1.15
        val boundText = formatForestBound(axisBound)
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp),
        ) {
            val midY = 14.dp.toPx()
            val zeroX = size.width / 2f
            val halfSpan = size.width * 0.46f
            fun xFor(v: Double): Float {
                val norm = (v / axisBound).toFloat().coerceIn(-1f, 1f)
                return zeroX + norm * halfSpan
            }

            // Practical significance threshold band (±ef.practicalThreshold)
            val thrLoX = xFor(-ef.practicalThreshold)
            val thrHiX = xFor(ef.practicalThreshold)
            if (thrHiX > thrLoX) {
                drawRect(
                    color = tokens.surfaceSlabWash,
                    topLeft = Offset(thrLoX, 3.dp.toPx()),
                    size = Size(thrHiX - thrLoX, 22.dp.toPx()),
                )
                val thrDash = PathEffect.dashPathEffect(floatArrayOf(2.5f, 3.5f))
                drawLine(
                    color = tokens.contentTertiary.copy(alpha = 0.55f),
                    start = Offset(thrLoX, 3.dp.toPx()),
                    end = Offset(thrLoX, 25.dp.toPx()),
                    strokeWidth = 0.75.dp.toPx(),
                    pathEffect = thrDash,
                )
                drawLine(
                    color = tokens.contentTertiary.copy(alpha = 0.55f),
                    start = Offset(thrHiX, 3.dp.toPx()),
                    end = Offset(thrHiX, 25.dp.toPx()),
                    strokeWidth = 0.75.dp.toPx(),
                    pathEffect = thrDash,
                )
            }

            drawLine(
                color = tokens.borderHairline,
                start = Offset(zeroX - halfSpan, midY),
                end = Offset(zeroX + halfSpan, midY),
                strokeWidth = 0.5.dp.toPx(),
            )
            drawLine(
                color = tokens.contentTertiary,
                start = Offset(zeroX, 2.dp.toPx()),
                end = Offset(zeroX, 25.dp.toPx()),
                strokeWidth = 0.75.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 3f)),
            )

            val loX = xFor(ef.ciLower95)
            val hiX = xFor(ef.ciUpper95)
            val ptX = xFor(ef.pointEstimate)
            drawLine(
                color = verdictColor,
                start = Offset(loX, midY),
                end = Offset(hiX, midY),
                strokeWidth = 2.dp.toPx(),
            )
            drawLine(verdictColor, Offset(loX, midY - 5.dp.toPx()), Offset(loX, midY + 5.dp.toPx()), strokeWidth = 1.5.dp.toPx())
            drawLine(verdictColor, Offset(hiX, midY - 5.dp.toPx()), Offset(hiX, midY + 5.dp.toPx()), strokeWidth = 1.5.dp.toPx())
            drawCircle(color = tokens.surfaceInstrument, radius = 4.8.dp.toPx(), center = Offset(ptX, midY))
            drawCircle(color = verdictColor, radius = 3.6.dp.toPx(), center = Offset(ptX, midY))

            val labelY = 27.dp.toPx()
            val leftMeasured = textMeasurer.measure("−$boundText", style = axisLabelStyle)
            val zeroMeasured = textMeasurer.measure("0", style = axisLabelStyle)
            val rightMeasured = textMeasurer.measure("+$boundText", style = axisLabelStyle)
            drawText(
                textLayoutResult = leftMeasured,
                topLeft = Offset(x = (zeroX - halfSpan).coerceAtLeast(0f), y = labelY),
            )
            drawText(
                textLayoutResult = zeroMeasured,
                topLeft = Offset(x = zeroX - zeroMeasured.size.width / 2f, y = labelY),
            )
            drawText(
                textLayoutResult = rightMeasured,
                topLeft = Offset(
                    x = (zeroX + halfSpan - rightMeasured.size.width).coerceAtMost(size.width - rightMeasured.size.width),
                    y = labelY,
                ),
            )
        }

        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val sign = if (ef.pointEstimate >= 0) "+" else ""
            Text(
                text = "Δ $sign${String.format(Locale.US, "%.1f", ef.pointEstimate)} ${ef.metric.unit} " +
                    "[${String.format(Locale.US, "%.1f", ef.ciLower95)}, ${String.format(Locale.US, "%.1f", ef.ciUpper95)}]",
                style = GooseType.MonoValue.copy(fontSize = 11.sp, color = verdictColor),
            )
            if (entry.observedConfounders.isNotEmpty()) {
                Text(
                    text = entry.observedConfounders.joinToString { it.label },
                    style = GooseType.MonoCaption.copy(color = GooseColors.Warning, fontSize = 10.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Text(
                    text = "±${formatForestBound(ef.practicalThreshold)} ${ef.metric.unit} band",
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary, fontSize = 10.sp),
                    maxLines = 1,
                )
            }
        }
    }
}

internal fun computeActivePhaseProgress(activeObservations: Int, requiredDays: Int): Float {
    if (requiredDays <= 0) return 0f
    return (activeObservations.toFloat() / requiredDays.toFloat()).coerceIn(0f, 1f)
}

internal fun formatForestBound(value: Double): String {
    val mag = abs(value)
    return if (mag >= 10.0 || abs(mag - mag.roundToInt()) < 0.05) {
        mag.roundToInt().toString()
    } else {
        String.format(Locale.US, "%.1f", mag)
    }
}

@Composable
private fun NewTrialProtocolDialog(
    nextTrialNumber: Int,
    customCompounds: List<PkCompoundSpec> = emptyList(),
    compoundOverrides: Map<String, PkCompoundOverride> = emptyMap(),
    onDismiss: () -> Unit,
    onFreeze: (String, Double, String, PrimaryMetric, EffectDirection, Int, Int) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var compound by remember { mutableStateOf("L-Theanine") }
    var doseText by remember { mutableStateOf("200") }
    var timing by remember { mutableStateOf("45 min pre-bed") }
    var metric by remember { mutableStateOf(PrimaryMetric.HRV_MS) }

    val pkGuidance = remember(compound, customCompounds, compoundOverrides) {
        resolveTrialCompoundPkAdvice(compound, customCompounds, compoundOverrides)
    }
    var durationDraft by remember {
        mutableStateOf(
            TrialProtocolDurationDraft(
                activeDaysText = pkGuidance.suggestedActiveDays.toString(),
                washoutDaysText = pkGuidance.suggestedWashoutDays.toString(),
            ),
        )
    }
    LaunchedEffect(pkGuidance.suggestedActiveDays, pkGuidance.suggestedWashoutDays) {
        durationDraft = reconcileTrialProtocolDurationDraft(durationDraft, pkGuidance)
    }

    val quickPickSpecs = remember(customCompounds) {
        buildList {
            add(PkCompoundCatalog.L_THEANINE)
            add(PkCompoundCatalog.CAFFEINE)
            add(PkCompoundCatalog.MELATONIN_IR)
            add(PkCompoundCatalog.CREATINE_MONOHYDRATE)
            add(PkCompoundCatalog.SEMAGLUTIDE_SC)
            add(PkCompoundCatalog.TIRZEPATIDE_SC)
            addAll(customCompounds.take(4))
        }
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = tokens.contentPrimary,
        unfocusedTextColor = tokens.contentPrimary,
        focusedBorderColor = tokens.contentPrimary,
        unfocusedBorderColor = tokens.borderGridRule,
        focusedLabelColor = tokens.contentSecondary,
        unfocusedLabelColor = tokens.contentTertiary,
        cursorColor = tokens.contentPrimary,
        focusedContainerColor = tokens.surfaceInstrument,
        unfocusedContainerColor = tokens.surfaceInstrument,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = tokens.surfaceSlab,
        titleContentColor = tokens.contentPrimary,
        textContentColor = tokens.contentSecondary,
        title = { Text("Freeze Protocol T-$nextTrialNumber", style = GooseType.CardTitle) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "Pre-registering locks your endpoint, dose, active ramp, and washout before baseline collection begins.",
                    style = GooseType.Caption,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    quickPickSpecs.forEach { spec ->
                        val selected = pkGuidance.matchedCompound?.id == spec.id
                        Box(
                            modifier = Modifier
                                .heightIn(min = 36.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (selected) tokens.contentPrimary else tokens.surfaceInstrument)
                                .border(
                                    0.5.dp,
                                    if (selected) tokens.contentPrimary else tokens.borderGridRule,
                                    RoundedCornerShape(6.dp),
                                )
                                .goosePressable(pressedScale = 0.96f) {
                                    compound = spec.name
                                    val defaultMg = if (spec.unitFamily == UnitFamily.MASS) {
                                        spec.defaultDose.toCanonical()
                                    } else {
                                        spec.defaultDose.amount
                                    }
                                    doseText = if (defaultMg >= 10.0) {
                                        String.format(Locale.US, "%.0f", defaultMg)
                                    } else {
                                        String.format(Locale.US, "%.2f", defaultMg).trimEnd('0').trimEnd('.')
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = spec.name.substringBefore(" ("),
                                style = GooseType.MonoCaption.copy(
                                    color = if (selected) tokens.contentOnPrimarySurface else tokens.contentSecondary,
                                ),
                                maxLines = 1,
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = compound,
                    onValueChange = { compound = it },
                    label = { Text("Compound / Intervention", style = GooseType.MonoCaption) },
                    textStyle = GooseType.TabularSmall,
                    singleLine = true,
                    shape = RoundedCornerShape(8.dp),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(tokens.surfaceInstrument)
                        .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = pkGuidance.summaryBadge,
                        style = GooseType.MonoLabel.copy(color = tokens.signalLabActive),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = pkGuidance.advice.rationale,
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedTextField(
                    value = doseText,
                    onValueChange = { doseText = it },
                    label = { Text("Dose (mg)", style = GooseType.MonoCaption) },
                    textStyle = GooseType.MonoValue,
                    singleLine = true,
                    shape = RoundedCornerShape(8.dp),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = durationDraft.activeDaysText,
                        onValueChange = { raw ->
                            val filtered = raw.filter(Char::isDigit)
                            durationDraft = durationDraft.copy(
                                activeDaysText = filtered,
                                activeEditedByUser = filtered.isNotEmpty(),
                            )
                        },
                        label = { Text("Active (d)", style = GooseType.MonoCaption) },
                        textStyle = GooseType.MonoValue,
                        singleLine = true,
                        shape = RoundedCornerShape(8.dp),
                        colors = fieldColors,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = durationDraft.washoutDaysText,
                        onValueChange = { raw ->
                            val filtered = raw.filter(Char::isDigit)
                            durationDraft = durationDraft.copy(
                                washoutDaysText = filtered,
                                washoutEditedByUser = filtered.isNotEmpty(),
                            )
                        },
                        label = { Text("Washout (d)", style = GooseType.MonoCaption) },
                        textStyle = GooseType.MonoValue,
                        singleLine = true,
                        shape = RoundedCornerShape(8.dp),
                        colors = fieldColors,
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(
                    value = timing,
                    onValueChange = { timing = it },
                    label = { Text("Timing Rule", style = GooseType.MonoCaption) },
                    textStyle = GooseType.TabularSmall,
                    singleLine = true,
                    shape = RoundedCornerShape(8.dp),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(PrimaryMetric.HRV_MS, PrimaryMetric.RHR_BPM, PrimaryMetric.DEEP_SLEEP_MIN).forEach { m ->
                        val selected = m == metric
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (selected) tokens.contentPrimary else tokens.surfaceInstrument)
                                .border(0.5.dp, if (selected) tokens.contentPrimary else tokens.borderGridRule, RoundedCornerShape(6.dp))
                                .goosePressable(pressedScale = 0.96f) { metric = m }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = m.displayName.substringBefore(" ").uppercase(),
                                style = GooseType.MonoLabel.copy(
                                    color = if (selected) tokens.contentOnPrimarySurface else tokens.contentSecondary,
                                ),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GooseGhostButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                GoosePrimaryButton(
                    text = "Freeze",
                    onClick = {
                        val dose = doseText.toDoubleOrNull()?.takeIf { it > 0.0 } ?: 100.0
                        val dir = if (metric == PrimaryMetric.RHR_BPM) EffectDirection.DECREASE else EffectDirection.INCREASE
                        val resolvedWashout = durationDraft.washoutDaysText.toIntOrNull()?.coerceIn(1, 180)
                            ?: pkGuidance.suggestedWashoutDays
                        val resolvedActive = durationDraft.activeDaysText.toIntOrNull()?.coerceIn(3, 180)
                            ?: pkGuidance.suggestedActiveDays
                        onFreeze(
                            compound.ifBlank { "Custom Stack" },
                            dose,
                            timing.ifBlank { "Daily" },
                            metric,
                            dir,
                            resolvedWashout,
                            resolvedActive,
                        )
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        },
    )
}

internal fun resolveAllLabCompoundSpecs(
    catalogSpecs: List<PkCompoundSpec>,
    customCompounds: List<PkCompoundSpec>,
): List<PkCompoundSpec> =
    (catalogSpecs + customCompounds).distinctBy { it.id.lowercase(Locale.US) }
