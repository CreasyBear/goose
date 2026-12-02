package com.noop.ui.goose

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.ai.AiCoach
import com.noop.ai.AiKeyStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.CaffeineDoseProposal
import com.noop.biohack.CaffeineRiskTier
import com.noop.biohack.ConfounderType
import com.noop.biohack.DoseEvent
import com.noop.biohack.JournalCatalogDescriptor
import com.noop.biohack.JournalProposal
import com.noop.biohack.JournalProposalOrigin
import com.noop.biohack.JournalSentenceParser
import com.noop.biohack.MealTimingClass
import com.noop.biohack.MealTimingProposal
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.ParsedCheckInDraft
import com.noop.biohack.Pharmacokinetics
import com.noop.core.CoreRead
import com.noop.core.CoreUserInputs
import com.noop.core.runCatchingCancellable
import com.noop.data.JournalEntry
import com.noop.data.WhoopRepository
import com.noop.prefs.NoopPrefs
import com.noop.ui.BottomBarStyleStore
import com.noop.ui.CoachVoiceInput
import com.noop.ui.DAILY_NOTE_CANONICAL
import com.noop.ui.JOURNAL_BACKFILL_DAYS
import com.noop.ui.JOURNAL_DEVICE_ID
import com.noop.ui.JournalAnswer
import com.noop.ui.JournalCatalogItem
import com.noop.ui.JournalKind
import com.noop.ui.isDailyNoteQuestion
import com.noop.ui.journalDayChipLabel
import com.noop.ui.normJournalKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private val checkInTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
private val RECURRING_DEFAULT_CHOICES: List<Pair<String, Boolean?>> = listOf(
    "Yes" to true,
    "No" to false,
    "Clear" to null,
)

// =============================================================================
// PURE DOMAIN HELPERS (JVM-TESTABLE)
// =============================================================================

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
internal fun formatImpactDeltaWithUnit(outcome: String, delta: Double): String {
    val lower = outcome.lowercase(Locale.US)
    val unit = when {
        lower.contains("hrv") -> " ms"
        lower.contains("rhr") || lower.contains("resting") -> " bpm"
        lower.contains("sleep") -> " min"
        lower.contains("recovery") || lower.contains("charge") || lower.contains("%") -> "%"
        else -> ""
    }
    return String.format(Locale.US, "%+.1f%s", delta, unit)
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
                biohackStore.logDose(
                    DoseEvent(
                        id = "journal_caf_${dayKey}_${dose.inferredEpochSec}_$idx",
                        compoundId = Pharmacokinetics.CAFFEINE.id,
                        compoundName = dose.label,
                        doseMg = dose.totalMg,
                        takenAtEpochSec = dose.inferredEpochSec,
                        halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
                    ),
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GooseJournalCheckIn(
    activeDate: LocalDate,
    today: LocalDate,
    onSelectDate: (LocalDate) -> Unit,
    catalog: List<JournalCatalogItem>,
    answersById: Map<String, JournalAnswer>,
    dailyNoteText: String?,
    defaults: Map<String, Boolean>,
    pendingDefaults: Map<String, Boolean>,
    timingState: JournalCheckInTimingState,
    ready: Boolean,
    loadError: String?,
    writeFailed: Boolean,
    onConfirmDraft: (
        confirmedProposals: List<JournalProposal>,
        caffeineDoses: List<CaffeineDoseProposal>,
        mealTiming: MealTimingProposal?,
        dailyNoteText: String?,
        saveDailyNote: Boolean,
        onFinished: (Boolean) -> Unit,
    ) -> Unit,
    onApplyNormalDay: () -> Unit,
    onSetBooleanAnswer: (question: String, value: Boolean?) -> Unit,
    onSetNumericAnswer: (question: String, value: Double?) -> Unit,
    onSetRecurringDefault: (question: String, value: Boolean?) -> Unit,
    onRefineWithCoach: ((String, List<String>, (List<JournalProposal>) -> Unit) -> Unit)? = null,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val zone = remember { ZoneId.systemDefault() }
    val activeDayKey = activeDate.toEpochDay()
    val plannedBedtimeSec = remember(activeDate, zone, timingState.metabolicLog?.bedtimeEpochSec) {
        timingState.metabolicLog?.bedtimeEpochSec
            ?: activeDate.atTime(23, 0).atZone(zone).toEpochSecond()
    }

    val structuredCatalog = remember(catalog) { filterStructuredJournalCatalog(catalog) }
    val parserDescriptors = remember(structuredCatalog) {
        structuredCatalog.map { it.toParserDescriptor() }
    }
    val loggedCount = remember(structuredCatalog, answersById) {
        countLoggedBehaviorsExcludingDailyNote(structuredCatalog, answersById)
    }
    val totalCount = structuredCatalog.size

    var sentence by rememberSaveable(activeDayKey) { mutableStateOf("") }
    var isRecording by remember(activeDayKey) { mutableStateOf(false) }
    var dictationBase by remember(activeDayKey) { mutableStateOf("") }
    var voiceStatus by remember(activeDayKey) { mutableStateOf<String?>(null) }
    var confirmDraft by remember(activeDayKey) { mutableStateOf<ParsedCheckInDraft?>(null) }
    var savingDraft by remember(activeDayKey) { mutableStateOf(false) }
    var confirmSaveError by remember(activeDayKey) { mutableStateOf<String?>(null) }
    var manualExpanded by rememberSaveable { mutableStateOf(false) }

    val caffeineAssessment = remember(timingState.todayDoses, plannedBedtimeSec) {
        Pharmacokinetics.assessCaffeineAtBedtime(timingState.todayDoses, plannedBedtimeSec)
    }
    val resolvedMealTiming = remember(
        timingState.nutritionLastMealEpochSec,
        timingState.metabolicLog,
        plannedBedtimeSec,
    ) {
        val bedSec = timingState.metabolicLog?.bedtimeEpochSec ?: plannedBedtimeSec
        Pharmacokinetics.resolveMealTiming(
            foodLogLastMealEpochSec = timingState.nutritionLastMealEpochSec,
            manualOverrideEpochSec = timingState.metabolicLog?.lastMealEpochSec,
            bedtimeEpochSec = bedSec,
            rhrNadirOffsetHours = timingState.metabolicLog?.rhrNadirOffsetHours,
        )
    }
    val liveDraft = remember(sentence, activeDate, zone, plannedBedtimeSec, parserDescriptors) {
        JournalSentenceParser.parse(
            sentence = sentence,
            date = activeDate,
            zone = zone,
            plannedBedtimeEpochSec = plannedBedtimeSec,
            catalog = parserDescriptors,
        )
    }

    val voiceInput = remember(context, activeDayKey) {
        CoachVoiceInput(
            context = context,
            onPartial = { partial ->
                val base = dictationBase.trim()
                sentence = if (base.isEmpty()) partial else "$base, $partial"
            },
            onFinal = { finalText ->
                isRecording = false
                val trimmed = finalText.trim()
                if (trimmed.isNotEmpty()) {
                    val base = dictationBase.trim()
                    sentence = if (base.isEmpty()) trimmed else "$base, $trimmed"
                }
            },
            onError = { err ->
                isRecording = false
                voiceStatus = err
            },
        )
    }
    DisposableEffect(voiceInput) {
        onDispose {
            voiceInput.stop()
            voiceInput.destroy()
            isRecording = false
        }
    }
    val voiceAvailable = remember(voiceInput) {
        runCatching { voiceInput.isAvailable() }.getOrDefault(false)
    }
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            voiceStatus = null
            dictationBase = sentence
            voiceInput.start()
            isRecording = voiceInput.recording()
        } else {
            voiceStatus = "Microphone permission required"
        }
    }

    val loggedItems = remember(structuredCatalog, answersById) {
        structuredCatalog.mapNotNull { item ->
            val ans = answersById[normJournalKey(item.canonical)] ?: return@mapNotNull null
            item to ans
        }
    }
    val catalogCanonicals = remember(structuredCatalog) {
        structuredCatalog.map { it.canonical }
    }
    val cafSummary = remember(caffeineAssessment) {
        "${String.format(Locale.US, "%.0f", caffeineAssessment.residualMgAtBedtime)} mg @ bed ${caffeineAssessment.riskTier.label.uppercase(Locale.US)}"
    }
    val mealSummary = remember(resolvedMealTiming) {
        resolvedMealTiming?.let { rm ->
            " · ${String.format(Locale.US, "%.1fh", rm.assessment.lastMealToBedtimeHours.coerceAtLeast(0.0))} pre-bed"
        }.orEmpty()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 44.dp),
    ) {
        // 1. 7-Day + Tomorrow horizontal chip strip
        item(key = "day_strip", contentType = "day_strip") {
            JournalDayChipStrip(
                activeDate = activeDate,
                today = today,
                onSelectDate = onSelectDate,
            )
            Spacer(Modifier.height(14.dp))
        }

        // 2. Hero 10-Second Speak-or-Type Check-In Composer
        item(key = "composer", contentType = "composer") {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "QUICK CHECK-IN",
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    )
                    if (isRecording) {
                        Text(
                            text = "LISTENING (ON-DEVICE)",
                            style = GooseType.MonoLabel.copy(color = tokens.signalLabActive),
                        )
                    } else if (sentence.isNotBlank()) {
                        val detected = liveDraft.journalProposals.size
                        Text(
                            text = if (detected > 0) "$detected DETECTED" else "DAILY NOTE",
                            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = sentence,
                        onValueChange = {
                            sentence = it
                            voiceStatus = null
                        },
                        placeholder = {
                            Text(
                                text = "e.g. 2 coffees before noon, late dinner 9:30, magnesium",
                                style = GooseType.Body.copy(color = tokens.contentTertiary),
                            )
                        },
                        textStyle = GooseType.Body.copy(color = tokens.contentPrimary),
                        minLines = 2,
                        maxLines = 4,
                        shape = GooseShapes.Card,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = tokens.contentPrimary,
                            unfocusedTextColor = tokens.contentPrimary,
                            focusedBorderColor = tokens.contentPrimary,
                            unfocusedBorderColor = tokens.borderGridRule,
                            cursorColor = tokens.contentPrimary,
                            focusedContainerColor = tokens.surfaceSlab,
                            unfocusedContainerColor = tokens.surfaceSlab,
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    if (voiceAvailable) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(GooseShapes.Card)
                                .background(
                                    if (isRecording) tokens.signalLabActive.copy(alpha = 0.16f)
                                    else tokens.surfaceElevated,
                                )
                                .border(
                                    width = 0.5.dp,
                                    color = if (isRecording) tokens.signalLabActive else tokens.borderGridRule,
                                    shape = GooseShapes.Card,
                                )
                                .goosePressable(pressedScale = 0.95f, role = Role.Button) {
                                    voiceStatus = null
                                    if (isRecording) {
                                        voiceInput.stop()
                                        isRecording = false
                                    } else if (voiceInput.isPermissionGranted()) {
                                        dictationBase = sentence
                                        voiceInput.start()
                                        isRecording = voiceInput.recording()
                                    } else {
                                        micPermissionLauncher.launch(voiceInput.requiredPermission)
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (isRecording) Icons.Rounded.GraphicEq else Icons.Rounded.Mic,
                                contentDescription = if (isRecording) "Stop on-device dictation" else "On-device voice check-in",
                                tint = if (isRecording) tokens.signalLabActive else tokens.contentPrimary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }

                val errMsg = voiceStatus
                if (!errMsg.isNullOrBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = errMsg,
                        style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                    )
                }

                // Live detected pill chips (<2 ms deterministic parse preview)
                if (sentence.isNotBlank() &&
                    (liveDraft.journalProposals.isNotEmpty() || liveDraft.caffeineDoses.isNotEmpty() || liveDraft.mealTiming != null)
                ) {
                    Spacer(Modifier.height(10.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        liveDraft.journalProposals.forEach { prop ->
                            val dotColor = if (prop.answeredYes) tokens.contentPrimary else tokens.signalStrain
                            val numVal = prop.numericValue
                            val answerLabel = when {
                                numVal != null -> formatProposalNumeric(numVal)
                                prop.answeredYes -> "YES"
                                else -> "NO"
                            }
                            DetectedBehaviorPill(
                                label = formatJournalBehaviorPillLabel(prop.displayName, answerLabel),
                                dotColor = dotColor,
                            )
                        }
                        if (liveDraft.caffeineDoses.isNotEmpty()) {
                            val totalMg = liveDraft.caffeineDoses.sumOf { it.totalMg }.roundToInt()
                            DetectedBehaviorPill(
                                label = "Caffeine ${totalMg} mg",
                                dotColor = tokens.signalRecoveryMid,
                            )
                        }
                        liveDraft.mealTiming?.let { meal ->
                            val timeLabel = Instant.ofEpochSecond(meal.inferredEpochSec)
                                .atZone(zone)
                                .format(checkInTimeFormatter)
                            val mealDot = when (meal.classification) {
                                MealTimingClass.OPTIMAL_FASTED -> tokens.signalRecoveryHigh
                                MealTimingClass.BORDERLINE -> tokens.signalRecoveryMid
                                MealTimingClass.LATE_MEAL -> tokens.signalWarning
                            }
                            DetectedBehaviorPill(
                                label = "Last meal $timeLabel",
                                dotColor = mealDot,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Primary Bone CTA + Quiet Hairline Normal Day CTA
                val detectedCount = liveDraft.journalProposals.size
                val reviewLabel = when {
                    detectedCount > 0 -> "Review & Log ($detectedCount detected)"
                    sentence.isNotBlank() -> "Review & Log (Daily note)"
                    else -> "Review & Log (0 detected)"
                }
                GoosePrimaryButton(
                    text = reviewLabel,
                    enabled = ready && sentence.isNotBlank(),
                    onClick = {
                        confirmSaveError = null
                        confirmDraft = liveDraft
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                if (ready && pendingDefaults.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    GooseGhostButton(
                        text = "Apply Normal Day (${pendingDefaults.size})",
                        enabled = ready,
                        accent = tokens.contentPrimary,
                        containerColor = tokens.surfaceSlab,
                        borderColor = tokens.borderGridRule,
                        onClick = onApplyNormalDay,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (loadError != null || writeFailed) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = loadError ?: "Couldn’t save every answer.",
                        style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                    )
                }
            }
        }

        // 3. Today's Logged Summary Pill Strip + Verbatim Daily Note
        if (loggedItems.isNotEmpty() || !dailyNoteText.isNullOrBlank()) {
            item(key = "logged_summary", contentType = "logged_summary") {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Spacer(Modifier.height(16.dp))
                    GooseHairlineDivider()
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "LOGGED SUMMARY",
                            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        )
                        Text(
                            text = "$loggedCount / $totalCount",
                            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                        )
                    }
                    if (loggedItems.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            loggedItems.forEach { (item, ans) ->
                                val valLabel = when {
                                    ans.numericValue != null -> {
                                        val unitSuffix = item.kind.unitLabel?.let { " $it" }.orEmpty()
                                        "${formatProposalNumeric(ans.numericValue)}$unitSuffix"
                                    }
                                    ans.yes -> "YES"
                                    else -> "NO"
                                }
                                val dotColor = if (ans.yes || ans.numericValue != null) {
                                    tokens.contentPrimary
                                } else {
                                    tokens.signalStrain
                                }
                                DetectedBehaviorPill(
                                    label = formatJournalBehaviorPillLabel(item.display, valLabel),
                                    dotColor = dotColor,
                                    onClick = { manualExpanded = true },
                                )
                            }
                        }
                    }
                    if (!dailyNoteText.isNullOrBlank()) {
                        Spacer(Modifier.height(10.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(GooseShapes.Card)
                                .background(tokens.surfaceSlab)
                                .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Text(
                                text = "DAILY NOTE",
                                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "“$dailyNoteText”",
                                style = GooseType.Body.copy(color = tokens.contentPrimary),
                            )
                        }
                    }
                }
            }
        }

        // 4. Compact Caffeine & Meal Timing Summary Row (full curve lives on 24h Unified Day Profile)
        item(key = "timing_header", contentType = "accordion_header") {
            Column(modifier = Modifier.fillMaxWidth()) {
                Spacer(Modifier.height(16.dp))
                GooseHairlineDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp),
                ) {
                    Text(
                        text = "CAFFEINE & MEAL TIMING",
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "$cafSummary$mealSummary",
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // 5. Collapsed Manual Toggles Accordion (virtualized items on expand)
        item(key = "manual_header", contentType = "accordion_header") {
            Column(modifier = Modifier.fillMaxWidth()) {
                GooseHairlineDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .goosePressable(pressedScale = 0.985f, role = Role.Button) {
                            manualExpanded = !manualExpanded
                        }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "MANUAL TOGGLES ($loggedCount / $totalCount)",
                            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "Tri-state YES / NO / SKIP & recurring defaults",
                            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                        )
                    }
                    Icon(
                        imageVector = if (manualExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (manualExpanded) "Collapse manual toggles" else "Expand manual toggles",
                        tint = tokens.contentTertiary,
                    )
                }
            }
        }

        if (manualExpanded) {
            item(key = "manual_progress", contentType = "manual_progress") {
                val completionFrac = if (totalCount > 0) {
                    (loggedCount.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f)
                } else 0f
                val allAnswered = totalCount > 0 && loggedCount == totalCount

                Column(modifier = Modifier.fillMaxWidth()) {
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "CHECK-IN PROGRESS",
                            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        )
                        Text(
                            text = "$loggedCount / $totalCount · ${(completionFrac * 100f).roundToInt()}%",
                            style = GooseType.MonoCaption.copy(
                                color = if (allAnswered) tokens.signalRecoveryHigh else tokens.contentPrimary,
                            ),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    GooseMicroTickBar(
                        fraction = completionFrac,
                        accent = if (allAnswered) tokens.signalRecoveryHigh else tokens.contentPrimary,
                        segments = totalCount.coerceIn(1, 20),
                        height = 6.dp,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Skip leaves day unrecorded",
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    )
                    Spacer(Modifier.height(10.dp))
                    GooseHairlineDivider()
                }
            }

            itemsIndexed(
                items = structuredCatalog,
                key = { _, item -> "manual_${item.canonical}" },
                contentType = { _, item ->
                    val stored = answersById[normJournalKey(item.canonical)]
                    if (item.kind is JournalKind.Numeric || stored?.numericValue != null) "manual_numeric" else "manual_bool"
                },
            ) { idx, item ->
                val question = item.canonical
                val id = normJournalKey(question)
                val stored = answersById[id]
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (item.kind is JournalKind.Numeric || stored?.numericValue != null) {
                        ManualNumericRow(
                            item = item,
                            value = stored?.numericValue,
                            enabled = ready,
                            onUpdate = { next -> onSetNumericAnswer(question, next) },
                        )
                    } else {
                        ManualBoolRow(
                            item = item,
                            stored = stored,
                            recurringDefault = defaults[id],
                            enabled = ready,
                            onSetAnswer = { value -> onSetBooleanAnswer(question, value) },
                            onSetDefault = { value -> onSetRecurringDefault(question, value) },
                        )
                    }
                    if (idx < structuredCatalog.lastIndex) GooseHairlineDivider()
                }
            }
        }
    }

    val activeDraft = confirmDraft
    val refineScope = rememberCoroutineScope()
    var confirmRefineError by remember(activeDayKey) { mutableStateOf<String?>(null) }
    val displayNamesByNorm = remember(structuredCatalog) {
        structuredCatalog.associate { normJournalKey(it.canonical) to it.display }
    }
    @Suppress("UNUSED_VARIABLE")
    val barCoachFlag = BottomBarStyleStore.coachEnabled
    var coachRefinementEligible by remember { mutableStateOf(false) }
    LaunchedEffect(onRefineWithCoach, context, barCoachFlag) {
        coachRefinementEligible = if (onRefineWithCoach != null) {
            true
        } else {
            withContext(Dispatchers.IO) {
                val provider = AiKeyStore.readProvider(context)
                canOfferJournalCoachRefinement(
                    coachEnabled = NoopPrefs.coachEnabled(context),
                    consentGranted = AiKeyStore.readConsent(context),
                    configured = isCoachConfigured(
                        provider = provider,
                        hasKey = hasProviderKey(context, provider),
                        customConnected = AiKeyStore.readCustomConnected(context),
                    ),
                )
            }
        }
    }
    val effectiveRefineWithCoach: ((String, List<String>, (List<JournalProposal>) -> Unit) -> Unit)? = remember(
        onRefineWithCoach,
        coachRefinementEligible,
        context,
        displayNamesByNorm,
    ) {
        if (onRefineWithCoach != null) {
            onRefineWithCoach
        } else if (!coachRefinementEligible) {
            null
        } else {
            { rawText: String, canonicals: List<String>, onResult: (List<JournalProposal>) -> Unit ->
                confirmRefineError = null
                refineScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatchingCancellable {
                            val appCtx = context.applicationContext
                            val coach = AiCoach(WhoopRepository.from(appCtx))
                            val systemPrompt = "Extract structured journal answers from one sentence. " +
                                "Return ONLY a JSON array of objects with keys canonical, yes, numeric, note. " +
                                "Only use canonical strings from the provided list. Never invent entries."
                            val userPrompt = buildString {
                                appendLine("Sentence: $rawText")
                                appendLine("Allowed canonicals:")
                                canonicals.forEach { appendLine("- $it") }
                            }
                            val reply = coach.completeMinimal(appCtx, systemPrompt, userPrompt)
                            parseCoachJournalRefinementJson(reply, canonicals, displayNamesByNorm)
                        }
                    }
                    result.onFailure { err ->
                        confirmRefineError = err.message?.takeIf { it.isNotBlank() }
                            ?: "Couldn’t refine with Coach. Check key and connection."
                    }
                    onResult(result.getOrDefault(emptyList()))
                }
            }
        }
    }
    if (activeDraft != null) {
        GooseJournalConfirmSheet(
            draft = activeDraft,
            existingTodayDoses = timingState.todayDoses,
            plannedBedtimeSec = plannedBedtimeSec,
            zone = zone,
            catalogCanonicals = catalogCanonicals,
            saving = savingDraft,
            saveError = confirmSaveError,
            refineError = confirmRefineError,
            onRefineWithCoach = effectiveRefineWithCoach,
            onDismiss = {
                if (!savingDraft) {
                    confirmDraft = null
                    confirmSaveError = null
                    confirmRefineError = null
                }
            },
            onSave = { payload ->
                if (savingDraft) return@GooseJournalConfirmSheet
                savingDraft = true
                confirmSaveError = null
                onConfirmDraft(
                    payload.proposals,
                    payload.caffeineDoses,
                    payload.mealTiming,
                    activeDraft.rawSentence,
                    payload.saveDailyNote,
                ) { succeeded ->
                    savingDraft = false
                    if (succeeded) {
                        confirmDraft = null
                        confirmSaveError = null
                        sentence = ""
                        voiceStatus = null
                    } else {
                        confirmSaveError = "Couldn’t save check-in. Retry."
                    }
                }
            },
        )
    }
}

// =============================================================================
// 1-TAP OBSIDIAN CONFIRM SHEET
// =============================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GooseJournalConfirmSheet(
    draft: ParsedCheckInDraft,
    existingTodayDoses: List<DoseEvent>,
    plannedBedtimeSec: Long,
    zone: ZoneId,
    catalogCanonicals: List<String>,
    saving: Boolean = false,
    saveError: String? = null,
    refineError: String? = null,
    onRefineWithCoach: ((String, List<String>, (List<JournalProposal>) -> Unit) -> Unit)? = null,
    onDismiss: () -> Unit,
    onSave: (ConfirmedCheckInPayload) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var editableProposals by remember(draft) {
        mutableStateOf(
            draft.journalProposals.map { EditableJournalProposal(it, it.answeredYes) },
        )
    }
    var includeCaffeineDoses by remember(draft) { mutableStateOf(draft.caffeineDoses.isNotEmpty()) }
    var includeMealTiming by remember(draft) { mutableStateOf(draft.mealTiming != null) }
    var saveDailyNote by remember(draft) { mutableStateOf(draft.rawSentence.isNotBlank()) }
    var refiningWithCoach by remember(draft) { mutableStateOf(false) }

    val confirmedPayload = remember(
        editableProposals,
        draft.caffeineDoses,
        includeCaffeineDoses,
        draft.mealTiming,
        includeMealTiming,
        saveDailyNote,
    ) {
        resolveConfirmedCheckInPayload(
            editableProposals = editableProposals,
            draftCaffeineDoses = draft.caffeineDoses,
            includeCaffeineDoses = includeCaffeineDoses,
            draftMealTiming = draft.mealTiming,
            includeMealTiming = includeMealTiming,
            saveDailyNote = saveDailyNote,
        )
    }
    val indexedActiveProposals = remember(editableProposals) {
        editableProposals.withIndex().filterNot { it.value.removed }
    }
    val effectiveCaffeineDoses = confirmedPayload.caffeineDoses
    val effectiveMealTiming = confirmedPayload.mealTiming

    val previewCaffeineAssessment = remember(existingTodayDoses, effectiveCaffeineDoses, plannedBedtimeSec) {
        if (effectiveCaffeineDoses.isEmpty()) null
        else {
            val draftEvents = effectiveCaffeineDoses.mapIndexed { idx, d ->
                DoseEvent(
                    id = "preview_caf_$idx",
                    compoundId = Pharmacokinetics.CAFFEINE.id,
                    compoundName = d.label,
                    doseMg = d.totalMg,
                    takenAtEpochSec = d.inferredEpochSec,
                    halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
                )
            }
            Pharmacokinetics.assessCaffeineAtBedtime(
                doses = existingTodayDoses + draftEvents,
                bedtimeEpochSec = plannedBedtimeSec,
            )
        }
    }
    val previewMealAssessment = remember(effectiveMealTiming, plannedBedtimeSec) {
        effectiveMealTiming?.let { meal ->
            Pharmacokinetics.classifyMealTiming(meal.inferredEpochSec, plannedBedtimeSec)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.surfaceSlab,
        contentColor = tokens.contentPrimary,
        shape = GooseShapes.Sheet,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 18.dp),
        ) {
            item(key = "confirm_header", contentType = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "CONFIRM CHECK-IN",
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    )
                    Text(
                        text = "${indexedActiveProposals.size} BEHAVIORS",
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    )
                }
                Spacer(Modifier.height(10.dp))
            }

            if (indexedActiveProposals.isEmpty()) {
                item(key = "confirm_empty", contentType = "empty") {
                    Text(
                        text = "No structured behaviors selected. Save as a daily note or edit your check-in.",
                        style = GooseType.Body.copy(color = tokens.contentSecondary),
                    )
                    Spacer(Modifier.height(10.dp))
                }
            } else {
                items(
                    items = indexedActiveProposals,
                    key = { (idx, row) -> "prop_${row.proposal.canonical}_$idx" },
                    contentType = { "proposal_row" },
                ) { (idx, row) ->
                    ConfirmProposalRow(
                        row = row,
                        onSetYes = { nextYes ->
                            editableProposals = editableProposals.toMutableList().also { list ->
                                list[idx] = row.copy(answeredYes = nextYes)
                            }
                        },
                        onRemove = {
                            editableProposals = editableProposals.toMutableList().also { list ->
                                list[idx] = row.copy(removed = true)
                            }
                        },
                    )
                    GooseHairlineDivider()
                }
            }

            // Pharmacokinetic preview strip with opt-out / remove controls
            if (previewCaffeineAssessment != null || previewMealAssessment != null) {
                item(key = "confirm_pk_preview", contentType = "pk_preview") {
                    Spacer(Modifier.height(10.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(GooseShapes.Card)
                            .background(tokens.surfaceInstrument)
                            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "PHARMACOKINETIC PREVIEW",
                            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        )
                        if (previewCaffeineAssessment != null && effectiveCaffeineDoses.isNotEmpty()) {
                            val cafColor = when (previewCaffeineAssessment.riskTier) {
                                CaffeineRiskTier.LOW -> tokens.signalRecoveryHigh
                                CaffeineRiskTier.MODERATE -> tokens.signalRecoveryMid
                                CaffeineRiskTier.HIGH -> tokens.signalRecoveryLow
                            }
                            val draftMg = effectiveCaffeineDoses.sumOf { it.totalMg }
                            val firstTime = Instant.ofEpochSecond(effectiveCaffeineDoses.first().inferredEpochSec)
                                .atZone(zone)
                                .format(checkInTimeFormatter)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "Caffeine: ${String.format(Locale.US, "%.0f", draftMg)} mg @ $firstTime → ${String.format(Locale.US, "%.0f", previewCaffeineAssessment.residualMgAtBedtime)} mg @ bed (${previewCaffeineAssessment.riskTier.label.uppercase(Locale.US)})",
                                    style = GooseType.MonoCaption.copy(color = cafColor),
                                    modifier = Modifier.weight(1f),
                                )
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(GooseShapes.Control)
                                        .background(tokens.surfaceElevated)
                                        .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
                                        .semantics { contentDescription = "Remove caffeine dose logging" }
                                        .goosePressable(pressedScale = 0.94f, role = Role.Button) {
                                            includeCaffeineDoses = false
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = null,
                                        tint = tokens.contentSecondary,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                        }
                        if (previewMealAssessment != null && effectiveMealTiming != null) {
                            val mealColor = when (previewMealAssessment.classification) {
                                MealTimingClass.OPTIMAL_FASTED -> tokens.signalRecoveryHigh
                                MealTimingClass.BORDERLINE -> tokens.signalRecoveryMid
                                MealTimingClass.LATE_MEAL -> tokens.signalWarning
                            }
                            val mealTime = Instant.ofEpochSecond(effectiveMealTiming.inferredEpochSec)
                                .atZone(zone)
                                .format(checkInTimeFormatter)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "Last meal: $mealTime → ${String.format(Locale.US, "%.1fh", previewMealAssessment.lastMealToBedtimeHours.coerceAtLeast(0.0))} pre-bed (${previewMealAssessment.classification.label})",
                                    style = GooseType.MonoCaption.copy(color = mealColor),
                                    modifier = Modifier.weight(1f),
                                )
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(GooseShapes.Control)
                                        .background(tokens.surfaceElevated)
                                        .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
                                        .semantics { contentDescription = "Remove meal timing logging" }
                                        .goosePressable(pressedScale = 0.94f, role = Role.Button) {
                                            includeMealTiming = false
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = null,
                                        tint = tokens.contentSecondary,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Save verbatim Daily Note toggle (default ON) + actions
            item(key = "confirm_footer", contentType = "footer") {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (draft.rawSentence.isNotBlank()) {
                        Spacer(Modifier.height(12.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Save verbatim Daily note",
                                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = draft.rawSentence.trim(),
                                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Switch(
                                checked = saveDailyNote,
                                onCheckedChange = { saveDailyNote = it },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = tokens.contentOnPrimarySurface,
                                    checkedTrackColor = tokens.contentPrimary,
                                    uncheckedThumbColor = tokens.contentSecondary,
                                    uncheckedTrackColor = tokens.surfaceElevated,
                                    uncheckedBorderColor = tokens.borderGridRule,
                                ),
                            )
                        }
                    }

                    // Optional Tier-2 Coach refinement hook (hidden when null; plumbed for Slice 2C)
                    if (onRefineWithCoach != null && draft.rawSentence.isNotBlank()) {
                        Spacer(Modifier.height(10.dp))
                        GooseGhostButton(
                            text = if (refiningWithCoach) "Refining with Coach…" else "Refine with Coach",
                            enabled = !refiningWithCoach && !saving,
                            accent = tokens.contentPrimary,
                            containerColor = tokens.surfaceInstrument,
                            borderColor = tokens.borderGridRule,
                            onClick = {
                                refiningWithCoach = true
                                onRefineWithCoach(draft.rawSentence, catalogCanonicals) { refined ->
                                    editableProposals = mergeRefinedProposals(editableProposals, refined)
                                    refiningWithCoach = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (!refineError.isNullOrBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = refineError,
                                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                            )
                        }
                    }

                    if (!saveError.isNullOrBlank()) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = saveError,
                            style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                        )
                    }

                    Spacer(Modifier.height(14.dp))
                    GoosePrimaryButton(
                        text = if (saving) "Saving…" else "Save Check-In",
                        enabled = !saving && confirmedPayload.hasAnythingToSave(draft.rawSentence),
                        onClick = { onSave(confirmedPayload) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

// =============================================================================
// SUB-COMPONENTS (STRICT LocalGooseTokens + GooseType + GooseShapes)
// =============================================================================

@Composable
private fun JournalDayChipStrip(
    activeDate: LocalDate,
    today: LocalDate,
    onSelectDate: (LocalDate) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val dayOffsets = remember { (JOURNAL_BACKFILL_DAYS.toLong() downTo -1L).toList() }
    val activeOffset = ChronoUnit.DAYS.between(activeDate, today)
    val listState = rememberLazyListState()
    LaunchedEffect(activeOffset) {
        dayOffsets.indexOf(activeOffset).takeIf { it >= 0 }?.let { listState.scrollToItem(it) }
    }
    LazyRow(
        state = listState,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        items(dayOffsets, key = { it }) { offset ->
            val selected = offset == activeOffset
            val bg by animateColorAsState(
                targetValue = if (selected) tokens.contentPrimary else tokens.surfaceElevated,
                animationSpec = GooseMotion.ColorTween,
                label = "journal_day_bg_$offset",
            )
            val fg by animateColorAsState(
                targetValue = if (selected) tokens.contentOnPrimarySurface else tokens.contentSecondary,
                animationSpec = GooseMotion.ColorTween,
                label = "journal_day_fg_$offset",
            )
            Box(
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .clip(GooseShapes.Pill)
                    .background(bg)
                    .border(
                        width = 0.5.dp,
                        color = if (selected) tokens.contentPrimary else tokens.borderHairline,
                        shape = GooseShapes.Pill,
                    )
                    .goosePressable(pressedScale = 0.96f, role = Role.Tab) {
                        onSelectDate(today.minusDays(offset))
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = journalDayChipLabel(offset).uppercase(Locale.US),
                    style = GooseType.MonoLabel.copy(
                        color = fg,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun DetectedBehaviorPill(
    label: String,
    dotColor: Color,
    onClick: (() -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val clickableMod = if (onClick != null) {
        Modifier.goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
    } else {
        Modifier
    }
    Row(
        modifier = Modifier
            .clip(GooseShapes.Pill)
            .background(tokens.surfaceElevated)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Pill)
            .then(clickableMod)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = label,
            style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ConfirmProposalRow(
    row: EditableJournalProposal,
    onSetYes: (Boolean) -> Unit,
    onRemove: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = row.proposal.displayName,
                    style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val metaParts = buildList {
                    if (row.answeredYes) {
                        row.proposal.numericValue?.let { add(formatProposalNumeric(it)) }
                    }
                    row.proposal.noteSnippet?.takeIf { it.isNotBlank() }?.let { add(it) }
                    if (row.proposal.origin == JournalProposalOrigin.COACH) add("COACH")
                }
                if (metaParts.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ConfirmPillToggle(
                    label = "YES",
                    active = row.answeredYes,
                    activeBg = tokens.contentPrimary,
                    activeFg = tokens.contentOnPrimarySurface,
                    onClick = { onSetYes(true) },
                )
                ConfirmPillToggle(
                    label = "NO",
                    active = !row.answeredYes,
                    activeBg = tokens.signalStrain,
                    activeFg = tokens.contentOnPrimarySurface,
                    onClick = { onSetYes(false) },
                )
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(GooseShapes.Control)
                        .background(tokens.surfaceElevated)
                        .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
                        .semantics { contentDescription = "Remove ${row.proposal.displayName}" }
                        .goosePressable(pressedScale = 0.94f, role = Role.Button, onClick = onRemove),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = null,
                        tint = tokens.contentSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ConfirmPillToggle(
    label: String,
    active: Boolean,
    activeBg: Color,
    activeFg: Color,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val bg by animateColorAsState(
        targetValue = if (active) activeBg else Color.Transparent,
        animationSpec = GooseMotion.ColorTween,
        label = "confirm_bg_$label",
    )
    val fg by animateColorAsState(
        targetValue = if (active) activeFg else tokens.contentSecondary,
        animationSpec = GooseMotion.ColorTween,
        label = "confirm_fg_$label",
    )
    Box(
        modifier = Modifier
            .height(36.dp)
            .clip(GooseShapes.Control)
            .background(bg)
            .border(
                width = 0.5.dp,
                color = if (active) activeBg else tokens.borderGridRule,
                shape = GooseShapes.Control,
            )
            .goosePressable(pressedScale = 0.95f, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(
                color = fg,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            ),
        )
    }
}

@Composable
private fun ManualBoolRow(
    item: JournalCatalogItem,
    stored: JournalAnswer?,
    recurringDefault: Boolean?,
    enabled: Boolean,
    onSetAnswer: (Boolean?) -> Unit,
    onSetDefault: (Boolean?) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val state = when (stored?.yes) {
        true -> JournalTriState.Yes
        false -> JournalTriState.No
        null -> JournalTriState.Skip
    }
    val statusDotColor = when (state) {
        JournalTriState.Yes -> tokens.contentPrimary
        JournalTriState.No -> tokens.signalStrain
        JournalTriState.Skip -> Color.Transparent
    }
    val statusTag = when (state) {
        JournalTriState.Yes -> "YES"
        JournalTriState.No -> "NO"
        JournalTriState.Skip -> "—"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(statusDotColor)
                    .border(
                        width = 1.dp,
                        color = if (state == JournalTriState.Skip) tokens.borderGridRule else statusDotColor,
                        shape = CircleShape,
                    ),
            )
            Text(
                text = item.display,
                style = GooseType.CardTitle.copy(
                    color = if (state == JournalTriState.Skip) tokens.contentSecondary else tokens.contentPrimary,
                ),
                modifier = Modifier.weight(1f),
            )
            Text(
                text = statusTag,
                style = GooseType.MonoLabel.copy(
                    color = when (state) {
                        JournalTriState.Yes -> tokens.contentPrimary
                        JournalTriState.No -> tokens.signalStrain
                        JournalTriState.Skip -> tokens.contentTertiary
                    },
                ),
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ManualTriStateChip(
                label = "YES",
                active = state == JournalTriState.Yes,
                activeBg = tokens.contentPrimary,
                activeFg = tokens.contentOnPrimarySurface,
                enabled = enabled,
                onClick = { onSetAnswer(true) },
                modifier = Modifier.weight(1f),
            )
            ManualTriStateChip(
                label = "NO",
                active = state == JournalTriState.No,
                activeBg = tokens.signalStrain,
                activeFg = tokens.contentOnPrimarySurface,
                enabled = enabled,
                onClick = { onSetAnswer(false) },
                modifier = Modifier.weight(1f),
            )
            ManualTriStateChip(
                label = "SKIP",
                active = state == JournalTriState.Skip,
                activeBg = tokens.surfaceElevated,
                activeFg = tokens.contentPrimary,
                enabled = enabled,
                onClick = { onSetAnswer(null) },
                modifier = Modifier.weight(1f),
            )
        }
        Box {
            var menu by remember(item.canonical) { mutableStateOf(false) }
            val label = when (recurringDefault) {
                true -> "Recurring default · Yes"
                false -> "Recurring default · No"
                null -> "Set recurring default"
            }
            TextButton(enabled = enabled, onClick = { menu = true }) {
                Text(
                    text = label,
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                )
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                for ((choice, value) in RECURRING_DEFAULT_CHOICES) {
                    DropdownMenuItem(
                        text = { Text(choice) },
                        onClick = {
                            onSetDefault(value)
                            menu = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ManualNumericRow(
    item: JournalCatalogItem,
    value: Double?,
    enabled: Boolean,
    onUpdate: (Double?) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val unitSuffix = item.kind.unitLabel?.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.display,
                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = value?.let { "${formatProposalNumeric(it)}$unitSuffix" } ?: "Unrecorded",
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            )
        }
        ManualStepButton(
            label = "−",
            enabled = enabled && (value ?: 0.0) > 0.0,
            onClick = { onUpdate(((value ?: 0.0) - 1.0).coerceAtLeast(0.0)) },
        )
        ManualStepButton(
            label = "+",
            enabled = enabled,
            onClick = { onUpdate((value ?: 0.0) + 1.0) },
        )
        if (value != null) {
            ManualStepButton(
                label = "CLR",
                enabled = enabled,
                onClick = { onUpdate(null) },
            )
        }
    }
}

@Composable
private fun ManualStepButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .height(36.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceElevated)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
            .goosePressable(enabled = enabled, pressedScale = 0.95f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(
                color = if (enabled) tokens.contentPrimary else tokens.contentTertiary,
            ),
        )
    }
}

@Composable
private fun ManualTriStateChip(
    label: String,
    active: Boolean,
    activeBg: Color,
    activeFg: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    val bg by animateColorAsState(
        targetValue = if (active) activeBg else Color.Transparent,
        animationSpec = GooseMotion.ColorTween,
        label = "manual_tri_bg_$label",
    )
    val fg by animateColorAsState(
        targetValue = if (active) activeFg else tokens.contentSecondary,
        animationSpec = GooseMotion.ColorTween,
        label = "manual_tri_fg_$label",
    )
    Box(
        modifier = modifier
            .height(36.dp)
            .clip(GooseShapes.Card)
            .background(bg)
            .border(0.5.dp, if (active) activeBg else tokens.borderGridRule, GooseShapes.Card)
            .goosePressable(enabled = enabled, pressedScale = 0.96f, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                color = fg,
            ),
        )
    }
}

private fun formatProposalNumeric(v: Double): String =
    if (v == kotlin.math.floor(v) && v.isFinite()) v.toInt().toString()
    else String.format(Locale.US, "%.1f", v)
