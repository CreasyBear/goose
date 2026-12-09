package com.noop.ui.biohack

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.biohack.ConfounderType
import com.noop.biohack.DoseEvent
import com.noop.biohack.EvidenceEntry
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.JournalImpactStatus
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.Nof1ProtocolEngine
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.ProtocolState
import com.noop.biohack.StackCompound
import com.noop.biohack.TrialRecord
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkTrialAdvice
import com.noop.core.CoreRead
import com.noop.ui.nutrition.NutritionDaySummary
import com.noop.ui.nutrition.extractNutritionDaySummary
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.sync.Mutex

internal data class LabScreenState(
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

internal fun resolveAllLabCompoundSpecs(
    catalogSpecs: List<PkCompoundSpec>,
    customCompounds: List<PkCompoundSpec>,
): List<PkCompoundSpec> =
    (catalogSpecs + customCompounds).distinctBy { it.id.lowercase(Locale.US) }
