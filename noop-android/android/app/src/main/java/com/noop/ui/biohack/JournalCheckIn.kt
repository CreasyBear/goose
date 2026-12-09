package com.noop.ui.biohack

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.noop.biohack.CaffeineDoseProposal
import com.noop.biohack.JournalProposal
import com.noop.biohack.JournalSentenceParser
import com.noop.biohack.MealTimingProposal
import com.noop.biohack.ParsedCheckInDraft
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.PkSnapshotLoader
import com.noop.ui.CoachVoiceInput
import com.noop.ui.JOURNAL_BACKFILL_DAYS
import com.noop.ui.JournalAnswer
import com.noop.ui.JournalCatalogItem
import com.noop.ui.JournalKind
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.JournalTriState
import com.noop.ui.journalDayChipLabel
import com.noop.ui.normJournalKey
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.launch

private val YES_NO_SKIP = listOf(JournalTriState.Yes to "Yes", JournalTriState.No to "No", JournalTriState.Skip to "Skip")

/**
 * The Journal check-in: one sentence typed or dictated on the phone, parsed live, reviewed in [GooseJournalConfirmSheet],
 * with every behaviour also answerable by hand.
 */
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
    val dates = rememberGooseDateFormats()
    val zone = remember { ZoneId.systemDefault() }
    val activeDayKey = activeDate.toEpochDay()
    val plannedBedtimeSec = remember(activeDate, zone, timingState.metabolicLog?.bedtimeEpochSec) {
        timingState.metabolicLog?.bedtimeEpochSec ?: PkSnapshotLoader.bedtimeFor(activeDate, zone)
    }
    val structuredCatalog = remember(catalog) { filterStructuredJournalCatalog(catalog) }
    val parserDescriptors = remember(structuredCatalog) { structuredCatalog.map { it.toParserDescriptor() } }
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

    // The same snapshot Today and Substances read, so all three print the same milligrams.
    val caffeineRead = rememberCaffeineAtBedtime(
        activeDate, zone, emptyList(), timingState.todayDoses, timingState.metabolicLog, plannedBedtimeSec,
    )
    val resolvedMealTiming = remember(timingState.nutritionLastMealEpochSec, timingState.metabolicLog, plannedBedtimeSec) {
        Pharmacokinetics.resolveMealTiming(
            foodLogLastMealEpochSec = timingState.nutritionLastMealEpochSec,
            manualOverrideEpochSec = timingState.metabolicLog?.lastMealEpochSec,
            bedtimeEpochSec = timingState.metabolicLog?.bedtimeEpochSec ?: plannedBedtimeSec,
            rhrNadirOffsetHours = timingState.metabolicLog?.rhrNadirOffsetHours,
        )
    }
    val liveDraft = remember(sentence, activeDate, zone, plannedBedtimeSec, parserDescriptors) {
        JournalSentenceParser.parse(
            sentence = sentence, date = activeDate, zone = zone,
            plannedBedtimeEpochSec = plannedBedtimeSec, catalog = parserDescriptors,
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
    val voiceAvailable = remember(voiceInput) { runCatching { voiceInput.isAvailable() }.getOrDefault(false) }
    val micPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            voiceStatus = null
            dictationBase = sentence
            voiceInput.start()
            isRecording = voiceInput.recording()
        } else {
            voiceStatus = "Microphone permission required"
        }
    }
    fun toggleDictation() {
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
    }

    val loggedItems = remember(structuredCatalog, answersById) {
        structuredCatalog.mapNotNull { item -> answersById[normJournalKey(item.canonical)]?.let { item to it } }
    }
    val timingLine = listOfNotNull(
        when (val read = caffeineRead) {
            null -> null
            is CaffeineRead.Unavailable -> "Caffeine unavailable"
            is CaffeineRead.Ready ->
                "${formatMilligrams(read.assessment.residualMgAtBedtime)} caffeine at bedtime · ${read.assessment.riskTier.label}"
        },
        resolvedMealTiming?.let {
            String.format(Locale.US, "last meal %.1f h before bed", it.assessment.lastMealToBedtimeHours.coerceAtLeast(0.0))
        },
    ).joinToString(" · ")
    val dayOffsets = remember { (JOURNAL_BACKFILL_DAYS.toLong() downTo -1L).toList() }
    val edge = Modifier.padding(horizontal = GooseSpacing.PageEdge)

    GoosePageShell(showHeader = false) {
        item(key = "day_tabs") {
            GooseUnderlineTabs(
                items = dayOffsets.map { it to journalDayChipLabel(it) },
                selected = ChronoUnit.DAYS.between(activeDate, today),
                onSelect = { onSelectDate(today.minusDays(it)) },
            )
        }
        item(key = "composer") {
            val detected = liveDraft.journalProposals.size
            GooseSection(
                title = "Quick check-in",
                trailingDoor = when {
                    isRecording -> "Listening on this phone"
                    sentence.isBlank() -> null
                    detected > 0 -> "$detected detected"
                    else -> "Daily note"
                },
            ) {
                GooseTextField(
                    value = sentence,
                    onValueChange = {
                        sentence = it
                        voiceStatus = null
                    },
                    placeholder = "2 coffees before noon, late dinner 9:30, magnesium",
                    singleLine = false,
                )
                if (voiceAvailable) {
                    GooseGhostButton(
                        text = if (isRecording) "Stop dictation" else "Dictate",
                        icon = if (isRecording) Icons.Rounded.GraphicEq else Icons.Rounded.Mic,
                        onClick = ::toggleDictation,
                        modifier = Modifier.fillMaxWidth().padding(top = GooseSpacing.S8),
                    )
                }
                voiceStatus?.takeIf { it.isNotBlank() }?.let {
                    Text(it, Modifier.padding(top = GooseSpacing.S8), style = GooseType.Caption.copy(color = tokens.signalWarning))
                }
                if (sentence.isNotBlank()) {
                    liveDraft.journalProposals.forEach { prop ->
                        GooseKeyValueRow(key = prop.displayName.trimEnd('?', ' '), value = journalAnswerWord(prop.answeredYes, prop.numericValue))
                    }
                    if (liveDraft.caffeineDoses.isNotEmpty()) {
                        GooseKeyValueRow(key = "Caffeine", value = formatMilligrams(liveDraft.caffeineDoses.sumOf { it.totalMg }))
                    }
                    liveDraft.mealTiming?.let { meal ->
                        GooseKeyValueRow(key = "Last meal", value = dates.time(meal.inferredEpochSec, zone))
                    }
                }
                Spacer(Modifier.height(GooseSpacing.S12))
                GoosePrimaryButton(
                    text = when {
                        detected > 0 -> "Review and log ($detected detected)"
                        sentence.isNotBlank() -> "Review and log (daily note)"
                        else -> "Review and log"
                    },
                    enabled = ready && sentence.isNotBlank(),
                    onClick = {
                        confirmSaveError = null
                        confirmDraft = liveDraft
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (ready && pendingDefaults.isNotEmpty()) {
                    GooseGhostButton(
                        text = "Apply normal day (${pendingDefaults.size})",
                        onClick = onApplyNormalDay,
                        modifier = Modifier.fillMaxWidth().padding(top = GooseSpacing.S8),
                    )
                }
                if (loadError != null || writeFailed) {
                    Text(
                        loadError ?: "Couldn’t save every answer.",
                        Modifier.padding(top = GooseSpacing.S8),
                        style = GooseType.Caption.copy(color = tokens.signalWarning),
                    )
                }
            }
        }
        if (loggedItems.isNotEmpty() || !dailyNoteText.isNullOrBlank()) {
            item(key = "logged_summary") {
                GooseSection(title = "Logged", trailingDoor = "$loggedCount of $totalCount") {
                    loggedItems.forEach { (item, ans) ->
                        GooseKeyValueRow(
                            key = item.display.trimEnd('?', ' '),
                            value = journalAnswerWord(ans.yes, ans.numericValue, item.kind.unitLabel),
                            onClick = { manualExpanded = true },
                        )
                    }
                    if (!dailyNoteText.isNullOrBlank()) {
                        Text("Daily note", Modifier.padding(top = GooseSpacing.S8), style = GooseType.Overline)
                        Text("“$dailyNoteText”", style = GooseType.Body.copy(color = tokens.contentPrimary))
                    }
                }
            }
        }
        if (timingLine.isNotEmpty()) {
            item(key = "timing") {
                GooseSection(title = "Caffeine and meal timing") { Text(timingLine, style = GooseType.Caption) }
            }
        }
        item(key = "manual_header") {
            GooseRecordRow(
                title = "Answer by hand",
                modifier = edge,
                subtitle = "$loggedCount of $totalCount answered · Skip leaves the day unrecorded",
                expanded = manualExpanded,
                onClick = { manualExpanded = !manualExpanded },
                belowContent = if (manualExpanded && totalCount > 0) {
                    { GooseProportionTrack(shares = listOf(GooseProportionShare(loggedCount.toFloat() / totalCount, tokens.contentPrimary))) }
                } else null,
            )
        }
        if (manualExpanded) {
            items(structuredCatalog, key = { "manual_${it.canonical}" }) { item ->
                val question = item.canonical
                val id = normJournalKey(question)
                val stored = answersById[id]
                if (item.kind is JournalKind.Numeric || stored?.numericValue != null) {
                    val value = stored?.numericValue
                    val unit = item.kind.unitLabel?.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
                    Column(edge) {
                        GooseStepperRow(
                            title = item.display,
                            subtitle = if (value == null) "Unrecorded" else null,
                            valueText = value?.let { formatProposalNumeric(it) + unit } ?: "—",
                            onDecrement = { onSetNumericAnswer(question, ((value ?: 0.0) - 1.0).coerceAtLeast(0.0)) },
                            onIncrement = { onSetNumericAnswer(question, (value ?: 0.0) + 1.0) },
                            canDecrement = ready && (value ?: 0.0) > 0.0,
                            canIncrement = ready,
                        )
                        if (value != null && ready) GooseTextDoor(text = "Clear ${item.display}", onClick = { onSetNumericAnswer(question, null) })
                    }
                } else {
                    val state = when (stored?.yes) {
                        true -> JournalTriState.Yes
                        false -> JournalTriState.No
                        null -> JournalTriState.Skip
                    }
                    val recurring = defaults[id]
                    GooseRecordRow(
                        title = item.display,
                        modifier = edge,
                        leadingDotColor = when (state) {
                            JournalTriState.Yes -> tokens.contentPrimary
                            JournalTriState.No -> tokens.signalStrain
                            JournalTriState.Skip -> tokens.trackSubtle
                        },
                        showChevron = false,
                        belowContent = {
                            Column {
                                GooseUnderlineTabs(
                                    items = YES_NO_SKIP,
                                    selected = state,
                                    onSelect = { picked ->
                                        if (ready) onSetBooleanAnswer(question, when (picked) {
                                            JournalTriState.Yes -> true
                                            JournalTriState.No -> false
                                            JournalTriState.Skip -> null
                                        })
                                    },
                                )
                                GooseTextDoor(
                                    text = when (recurring) {
                                        true -> "Recurring default: yes"
                                        false -> "Recurring default: no"
                                        null -> "Set recurring default"
                                    },
                                    onClick = if (ready) ({ onSetRecurringDefault(question, nextRecurringDefault(recurring)) }) else null,
                                )
                            }
                        },
                    )
                }
            }
        }
    }

    val activeDraft = confirmDraft
    var confirmRefineError by remember(activeDayKey) { mutableStateOf<String?>(null) }
    val refine = rememberJournalCoachRefinement(onRefineWithCoach, structuredCatalog) { confirmRefineError = it }
    if (activeDraft != null) {
        GooseJournalConfirmSheet(
            draft = activeDraft,
            activeDate = activeDate,
            existingTodayDoses = timingState.todayDoses,
            plannedBedtimeSec = plannedBedtimeSec,
            zone = zone,
            catalogCanonicals = structuredCatalog.map { it.canonical },
            saving = savingDraft,
            saveError = confirmSaveError,
            refineError = confirmRefineError,
            onRefineWithCoach = refine,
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
                onConfirmDraft(payload.proposals, payload.caffeineDoses, payload.mealTiming, activeDraft.rawSentence, payload.saveDailyNote) { succeeded ->
                    savingDraft = false
                    if (succeeded) {
                        confirmDraft = null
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

