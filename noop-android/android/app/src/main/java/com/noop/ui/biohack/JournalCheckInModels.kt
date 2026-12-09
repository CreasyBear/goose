package com.noop.ui.biohack

import android.content.Context
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.CaffeineDoseProposal
import com.noop.biohack.ConfounderType
import com.noop.biohack.DoseEvent
import com.noop.biohack.JournalCatalogDescriptor
import com.noop.biohack.JournalProposal
import com.noop.biohack.JournalProposalOrigin
import com.noop.biohack.JournalSentenceParser
import com.noop.biohack.MealTimingProposal
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.captureOffsetSeconds
import com.noop.core.CoreRead
import com.noop.core.CoreUserInputs
import com.noop.core.runCatchingCancellable
import com.noop.data.JournalEntry
import com.noop.ui.DAILY_NOTE_CANONICAL
import com.noop.ui.JOURNAL_DEVICE_ID
import com.noop.ui.JournalAnswer
import com.noop.ui.JournalCatalogItem
import com.noop.ui.JournalImpactItemUi
import com.noop.ui.strain.matches
import com.noop.ui.isDailyNoteQuestion
import com.noop.ui.normJournalKey
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** Outcome filter tabs for the 3-tier Journal Impact forest plot. */
internal enum class JournalImpactOutcomeFilter(val label: String) {
    ALL("ALL"),
    HRV("HRV"),
    RHR("RHR"),
    SLEEP("SLEEP"),
    RECOVERY("RECOVERY");

    fun matches(outcome: String): Boolean = when (this) {
        ALL -> true
        HRV -> outcome.contains("hrv", ignoreCase = true)
        RHR -> outcome.contains("rhr", ignoreCase = true) || outcome.contains("resting", ignoreCase = true)
        SLEEP -> outcome.contains("sleep", ignoreCase = true)
        RECOVERY -> outcome.contains("recovery", ignoreCase = true) || outcome.contains("charge", ignoreCase = true)
    }
}

/** Honest 3-tier partition of [JournalImpactItemUi] rows. */
internal data class JournalImpactTieredPartition(
    val verifiedSignals: List<JournalImpactItemUi.ImpactRanked>,
    val noClearEffect: List<JournalImpactItemUi.ImpactRanked>,
    val building: List<JournalImpactItemUi.ImpactBuilding>,
)

internal fun buildCheckInCaffeineDoseEvent(
    dayKey: String,
    index: Int,
    dose: CaffeineDoseProposal,
    zone: ZoneId = ZoneId.systemDefault(),
): DoseEvent {
    val inferredSec = dose.inferredEpochSec
    return DoseEvent(
        id = "journal_caf_${dayKey}_${inferredSec}_$index",
        compoundId = Pharmacokinetics.CAFFEINE.id,
        compoundName = dose.label,
        doseMg = dose.totalMg,
        takenAtEpochSec = inferredSec,
        halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
        utcOffsetSeconds = captureOffsetSeconds(inferredSec, zone),
    )
}

/** Saving a check-in again must not fail: update a changed dose, skip one the owner removed. */
internal fun BiohackStore.saveCheckInDose(dose: DoseEvent) {
    when {
        getDoseById(dose.id) != null -> updateDose(dose)
        doseRetired(dose.id) -> Unit
        else -> logDose(dose)
    }
}

/**
 * Partitions longitudinal impact rows into 3 honest tiers:
 * 1. [JournalImpactTieredPartition.verifiedSignals]: `fdrSignificant && excludesZero`, sorted by `abs(effectDelta)` desc.
 * 2. [JournalImpactTieredPartition.noClearEffect]: ranked pairs where `!fdrSignificant || !excludesZero`.
 * 3. [JournalImpactTieredPartition.building]: silent `1..9/10` progress rows sorted closest-to-10 first.
 */
internal fun partitionJournalImpactTiers(
    items: List<JournalImpactItemUi>,
    outcomeFilter: JournalImpactOutcomeFilter = JournalImpactOutcomeFilter.ALL,
): JournalImpactTieredPartition {
    val ranked = items
        .filterIsInstance<JournalImpactItemUi.ImpactRanked>()
        .filter { outcomeFilter.matches(it.outcome) }
    val verified = ranked
        .filter { it.fdrSignificant && it.excludesZero }
        .sortedWith(
            compareByDescending<JournalImpactItemUi.ImpactRanked> { abs(it.effectDelta) }
                .thenBy { it.displayName.lowercase(Locale.US) }
                .thenBy { it.outcome.lowercase(Locale.US) },
        )
    val noClear = ranked
        .filter { !it.fdrSignificant || !it.excludesZero }
        .sortedWith(
            compareByDescending<JournalImpactItemUi.ImpactRanked> { abs(it.effectDelta) }
                .thenBy { it.displayName.lowercase(Locale.US) }
                .thenBy { it.outcome.lowercase(Locale.US) },
        )
    val building = items
        .filterIsInstance<JournalImpactItemUi.ImpactBuilding>()
        .filter { outcomeFilter.matches(it.outcome) }
        .sortedWith(
            compareByDescending<JournalImpactItemUi.ImpactBuilding> { it.minGroupCount }
                .thenBy { it.displayName.lowercase(Locale.US) }
                .thenBy { it.outcome.lowercase(Locale.US) },
        )
    return JournalImpactTieredPartition(
        verifiedSignals = verified,
        noClearEffect = noClear,
        building = building,
    )
}

/** Formats a behavior chip label cleanly without trailing question marks (`"Any alcohol · NO"`). */
internal fun formatJournalBehaviorPillLabel(label: String, value: String): String =
    "${label.trimEnd('?', ' ')} · $value"

/** Formats a signed impact delta with its canonical outcome unit (`+6.4 ms`, `-2.1 bpm`, `+4.2%`, `+18.0 min`). */
internal fun formatImpactDeltaWithUnit(outcome: String, delta: Double): String =
    String.format(Locale.US, "%+.1f%s", delta, impactOutcomeUnit(outcome))

/** The unit an outcome's difference prints in, with its leading space; empty when the outcome has none. */
internal fun impactOutcomeUnit(outcome: String): String {
    val lower = outcome.lowercase(Locale.US)
    return when {
        lower.contains("hrv") -> " ms"
        lower.contains("rhr") || lower.contains("resting") -> " bpm"
        lower.contains("sleep") -> " min"
        lower.contains("recovery") || lower.contains("charge") || lower.contains("%") -> "%"
        else -> ""
    }
}

/** Filters the reserved `"Daily note"` row out of the structured behavior catalog. */
internal fun filterStructuredJournalCatalog(catalog: List<JournalCatalogItem>): List<JournalCatalogItem> =
    catalog.filterNot { isDailyNoteQuestion(it.canonical) }

/** Counts logged structured behaviors for [catalog], strictly excluding [DAILY_NOTE_CANONICAL]. */
internal fun countLoggedBehaviorsExcludingDailyNote(
    catalog: List<JournalCatalogItem>,
    answersById: Map<String, JournalAnswer>,
): Int {
    val structured = filterStructuredJournalCatalog(catalog)
    return structured.count { item ->
        val id = normJournalKey(item.canonical)
        !isDailyNoteQuestion(item.canonical) && id in answersById
    }
}

/** Extracts the verbatim daily note from merged [JournalEntry] rows for a day, or null if absent/blank. */
internal fun extractDailyNoteText(entries: List<JournalEntry>): String? =
    entries.lastOrNull { isDailyNoteQuestion(it.question) }
        ?.notes
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

internal fun JournalCatalogItem.toParserDescriptor(): JournalCatalogDescriptor =
    JournalCatalogDescriptor(
        canonical = canonical,
        displayName = display,
        aliases = aliases,
        isNumeric = kind.isNumeric,
        unit = kind.unitLabel,
    )

internal fun mergeRefinedProposals(
    current: List<EditableJournalProposal>,
    refined: List<JournalProposal>,
): List<EditableJournalProposal> {
    val out = current.toMutableList()
    for (incoming in refined) {
        val norm = normJournalKey(incoming.canonical)
        val idx = out.indexOfFirst { normJournalKey(it.proposal.canonical) == norm }
        val tagged = incoming.copy(origin = JournalProposalOrigin.COACH)
        if (idx >= 0) {
            out[idx] = EditableJournalProposal(
                proposal = tagged,
                answeredYes = tagged.answeredYes,
                removed = false,
            )
        } else {
            out.add(
                EditableJournalProposal(
                    proposal = tagged,
                    answeredYes = tagged.answeredYes,
                    removed = false,
                ),
            )
        }
    }
    return out
}

internal data class EditableJournalProposal(
    val proposal: JournalProposal,
    val answeredYes: Boolean,
    val removed: Boolean = false,
)

internal data class JournalCheckInTimingState(
    val todayDoses: List<DoseEvent> = emptyList(),
    val metabolicLog: MetabolicDayLog? = null,
    val nutritionLastMealEpochSec: Long? = null,
)

internal data class ConfirmedCheckInPayload(
    val proposals: List<JournalProposal>,
    val caffeineDoses: List<CaffeineDoseProposal>,
    val mealTiming: MealTimingProposal?,
    val saveDailyNote: Boolean,
) {
    fun hasAnythingToSave(rawSentence: String): Boolean =
        proposals.isNotEmpty() ||
            caffeineDoses.isNotEmpty() ||
            mealTiming != null ||
            (saveDailyNote && rawSentence.isNotBlank())
}

/**
 * Resolves the exact confirmed check-in payload from the user's Confirm Sheet edits:
 * - Clears [JournalProposal.numericValue] to `null` whenever a proposal is toggled to `NO`.
 * - Drops caffeine doses when the user opted out of caffeine logging.
 * - Suppresses [MealTimingProposal] (and its `LATE_MEAL` confounder) when the user opted out of
 *   meal timing OR removed/flipped the `Did you eat close to bedtime?` proposal to `NO`.
 */
internal fun resolveConfirmedCheckInPayload(
    editableProposals: List<EditableJournalProposal>,
    draftCaffeineDoses: List<CaffeineDoseProposal>,
    includeCaffeineDoses: Boolean,
    draftMealTiming: MealTimingProposal?,
    includeMealTiming: Boolean,
    saveDailyNote: Boolean,
): ConfirmedCheckInPayload {
    val finalProposals = editableProposals
        .filterNot { it.removed }
        .map { row ->
            row.proposal.copy(
                answeredYes = row.answeredYes,
                numericValue = if (row.answeredYes) row.proposal.numericValue else null,
            )
        }
    val lateMealNorm = normJournalKey(JournalSentenceParser.CANONICAL_LATE_MEAL)
    val lateMealRow = editableProposals.firstOrNull { normJournalKey(it.proposal.canonical) == lateMealNorm }
    val lateMealSuppressed = lateMealRow != null && (
        lateMealRow.removed ||
            (!lateMealRow.answeredYes && (draftMealTiming?.countsAsConfounder == true || lateMealRow.proposal.answeredYes))
        )
    val effectiveMealTiming = if (includeMealTiming && !lateMealSuppressed) draftMealTiming else null
    val effectiveCaffeineDoses = if (includeCaffeineDoses) draftCaffeineDoses else emptyList()
    return ConfirmedCheckInPayload(
        proposals = finalProposals,
        caffeineDoses = effectiveCaffeineDoses,
        mealTiming = effectiveMealTiming,
        saveDailyNote = saveDailyNote,
    )
}

// =============================================================================
// ATOMIC ZERO-MIGRATION SAVE PATH (STRICTLY ON Dispatchers.IO)
// =============================================================================

/**
 * Atomically persists a confirmed conversational check-in draft:
 * 1. Opens [CoreRead] on IO so direct callers are safe even before screen hydration.
 * 2. Upserts confirmed [JournalProposal] rows strictly under [JOURNAL_DEVICE_ID] (`"noop-journal"`)
 *    via [CoreUserInputs.withJournalWriteLock], never mutating `"my-whoop"` rows.
 * 3. Optionally writes the verbatim check-in sentence under [DAILY_NOTE_CANONICAL] (`"Daily note"`).
 * 4. Logs confirmed caffeine [DoseEvent]s via [BiohackStoreProvider] and updates
 *    [MetabolicDayLog.lastMealEpochSec] serialized via [applySerializedMetabolicMutation].
 * 5. `CoreUserInputs` triggers `CoreRuntime.noteDataChanged()` on journal writes so Today,
 *    Evening Rhythm, and Impact refresh cleanly.
 */
internal suspend fun saveCheckInDraft(
    context: Context,
    store: CoreUserInputs,
    dayKey: String,
    plannedBedtimeSec: Long,
    confirmedProposals: List<JournalProposal>,
    caffeineDoses: List<CaffeineDoseProposal>,
    mealTiming: MealTimingProposal?,
    dailyNoteText: String?,
    saveDailyNote: Boolean,
    metabolicMutex: Mutex,
    zone: ZoneId = ZoneId.systemDefault(),
): Result<Unit> = withContext(Dispatchers.IO) {
    runCatchingCancellable {
        CoreRead.open(context)
        val rows = buildList {
            for (proposal in confirmedProposals) {
                add(
                    JournalEntry(
                        deviceId = JOURNAL_DEVICE_ID,
                        day = dayKey,
                        question = proposal.canonical,
                        answeredYes = proposal.answeredYes,
                        notes = proposal.noteSnippet,
                        numericValue = proposal.numericValue,
                    ),
                )
            }
            val cleanNote = dailyNoteText?.trim().orEmpty()
            if (saveDailyNote && cleanNote.isNotEmpty()) {
                add(
                    JournalEntry(
                        deviceId = JOURNAL_DEVICE_ID,
                        day = dayKey,
                        question = DAILY_NOTE_CANONICAL,
                        answeredYes = true,
                        notes = cleanNote,
                    ),
                )
            }
        }
        if (rows.isNotEmpty()) {
            CoreUserInputs.withJournalWriteLock { scope ->
                scope.write(store, rows)
            }
        }
        if (caffeineDoses.isNotEmpty() || mealTiming != null) {
            val biohackStore = BiohackStoreProvider.get(context)
            for ((idx, dose) in caffeineDoses.withIndex()) {
                biohackStore.saveCheckInDose(
                    buildCheckInCaffeineDoseEvent(dayKey, idx, dose, zone),
                )
            }
            if (mealTiming != null) {
                applySerializedMetabolicMutation(
                    mutex = metabolicMutex,
                    readLatest = {
                        biohackStore.metabolicLog(dayKey)
                            ?: MetabolicDayLog(date = dayKey, bedtimeEpochSec = plannedBedtimeSec)
                    },
                    writeUpdated = { updated -> biohackStore.saveMetabolicLog(updated) },
                    transform = { current ->
                        val nextConfounders = if (mealTiming.countsAsConfounder) {
                            current.confounders + ConfounderType.LATE_MEAL
                        } else {
                            current.confounders - ConfounderType.LATE_MEAL
                        }
                        current.copy(
                            lastMealEpochSec = mealTiming.inferredEpochSec,
                            confounders = nextConfounders,
                        )
                    },
                )
            }
        }
    }
}

// =============================================================================
// 10-SECOND CONVERSATIONAL CHECK-IN COMPOSABLE
// =============================================================================

internal fun formatProposalNumeric(v: Double): String =
    if (v == kotlin.math.floor(v) && v.isFinite()) v.toInt().toString()
    else String.format(Locale.US, "%.1f", v)

/** "28 mg" with a non-breaking space, so the number never leaves its unit at a line end. */
internal fun formatMilligrams(mg: Double): String = String.format(Locale.US, "%.0f mg", mg)

internal fun journalAnswerWord(yes: Boolean, numeric: Double?, unit: String? = null): String = when {
    numeric != null -> formatProposalNumeric(numeric) + unit?.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
    yes -> "Yes"
    else -> "No"
}

/** A recurring default cycles none, yes, no on each tap. */
internal fun nextRecurringDefault(current: Boolean?): Boolean? = when (current) {
    null -> true
    true -> false
    false -> null
}
