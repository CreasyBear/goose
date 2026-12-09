package com.noop.ui.today

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel as screenViewModel
import com.noop.BuildConfig
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.CaffeineDoseProposal
import com.noop.biohack.JournalProposal
import com.noop.biohack.MealTimingProposal
import com.noop.biohack.PkSnapshotLoader
import com.noop.core.CoreFood
import com.noop.core.CoreJournal
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreUserInputs
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.data.JournalEntry
import com.noop.ui.AppViewModel
import com.noop.ui.JOURNAL_DEVICE_ID
import com.noop.ui.JournalAnswer
import com.noop.ui.JournalCatalogItem
import com.noop.ui.JournalCheckInDay
import com.noop.ui.JournalCheckInState
import com.noop.ui.JournalIsolation
import com.noop.ui.JournalRecurringDefaults
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.biohack.GooseJournalImpactInputs
import com.noop.ui.biohack.JournalCheckInTimingState
import com.noop.ui.biohack.JournalImpactEvaluation
import com.noop.ui.biohack.JournalImpactRevision
import com.noop.ui.biohack.JournalImpactSelection
import com.noop.ui.biohack.countLoggedBehaviorsExcludingDailyNote
import com.noop.ui.biohack.extractDailyNoteText
import com.noop.ui.nutrition.extractNutritionDaySummary
import com.noop.ui.biohack.filterStructuredJournalCatalog
import com.noop.ui.strain.matches
import com.noop.ui.biohack.rememberJournalImpactRevision
import com.noop.ui.biohack.resolveJournalSpellings
import com.noop.ui.biohack.saveCheckInDraft
import com.noop.ui.isDailyNoteQuestion
import com.noop.ui.loadStrictJournalCatalogItems
import com.noop.ui.biohack.GooseJournalCheckIn
import com.noop.ui.logicalDayNow
import com.noop.ui.normJournalKey
import com.noop.ui.resolveJournalItems
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

private enum class JournalTab(val label: String) {
    CheckIn("Check-In"),
    Impact("Impact"),
}

private val JOURNAL_TAB_ITEMS: List<Pair<JournalTab, String>> = JournalTab.entries.map { it to it.label }

internal fun buildJournalCatalogAliasIndex(catalog: List<JournalCatalogItem>): Map<String, String> =
    buildMap(catalog.size * 2) {
        for (item in catalog) {
            val canonicalNorm = normJournalKey(item.canonical)
            putIfAbsent(canonicalNorm, canonicalNorm)
            for (alias in item.aliases) putIfAbsent(normJournalKey(alias), canonicalNorm)
        }
    }

internal fun mapJournalAnswersById(
    answers: Map<String, JournalAnswer>,
    aliasIndex: Map<String, String>,
): Map<String, JournalAnswer> = buildMap(answers.size) {
    for ((question, answer) in answers) {
        if (isDailyNoteQuestion(question)) continue
        val norm = normJournalKey(question)
        put(aliasIndex[norm] ?: norm, answer)
    }
}

@Composable
internal fun GooseJournalScreen(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenImpactDetail: (canonical: String, outcome: String, select: () -> String?) -> Unit = { _, _, _ -> },
    onRefineWithCoach: ((String, List<String>, (List<JournalProposal>) -> Unit) -> Unit)? = null,
    checkInSlot: (@Composable (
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
        onConfirmDraft: (List<JournalProposal>, List<CaffeineDoseProposal>, MealTimingProposal?, String?, Boolean, (Boolean) -> Unit) -> Unit,
        onApplyNormalDay: () -> Unit,
        onSetBooleanAnswer: (String, Boolean?) -> Unit,
        onSetNumericAnswer: (String, Double?) -> Unit,
        onSetRecurringDefault: (String, Boolean?) -> Unit,
        onRefineWithCoach: ((String, List<String>, (List<JournalProposal>) -> Unit) -> Unit)?,
    ) -> Unit)? = { activeDate, today, onSelectDate, catalog, answersById, dailyNoteText, defaults, pending, timing, ready, loadError, writeFailed, onConfirmDraft, onApplyNormalDay, onSetBoolean, onSetNumeric, onSetRecurring, onRefine ->
        GooseJournalCheckIn(
            activeDate = activeDate, today = today, onSelectDate = onSelectDate, catalog = catalog,
            answersById = answersById, dailyNoteText = dailyNoteText, defaults = defaults, pendingDefaults = pending,
            timingState = timing, ready = ready, loadError = loadError, writeFailed = writeFailed,
            onConfirmDraft = onConfirmDraft, onApplyNormalDay = onApplyNormalDay, onSetBooleanAnswer = onSetBoolean,
            onSetNumericAnswer = onSetNumeric, onSetRecurringDefault = onSetRecurring, onRefineWithCoach = onRefine,
        )
    },
) {
    val context = LocalContext.current
    val today = remember { logicalDayNow() }
    val zone = remember { ZoneId.systemDefault() }
    var activeDate by remember(selectedDate) { mutableStateOf(selectedDate) }
    val revision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val strapId by viewModel.authoritativeDeviceIdFlow.collectAsStateWithLifecycle()
    val impactKey = rememberJournalImpactRevision(activeDate, strapId, revision)
    suspend fun currentImpactKey() = JournalImpactRevision.capture(activeDate, viewModel.authoritativeDeviceIdFlow.value)
    val selection = screenViewModel<JournalImpactSelection>()
    val store = remember(context) { CoreUserInputs(context.applicationContext) }
    val metabolicMutex = remember { Mutex() }

    suspend fun readCatalog(): List<JournalCatalogItem> {
        val sourceIds = viewModel.repo.importedSourceIds(strapId)
        val imported = CoreJournal.distinctQuestions(sourceIds) ?: run {
            val fallbackFrom = DayKey.format(activeDate.minusDays(CoreJournal.CATALOG_FALLBACK_WINDOW_DAYS))
            val fallbackTo = DayKey.format(maxOf(activeDate, today.plusDays(1)))
            sourceIds.flatMap { id -> store.journal(id, fallbackFrom, fallbackTo).map { it.question } }.distinct()
        }
        return filterStructuredJournalCatalog(resolveJournalItems(imported, loadStrictJournalCatalogItems(context)))
    }

    val dayKey = DayKey.format(activeDate)
    val dayStartSec = remember(activeDate, zone) { activeDate.atStartOfDay(zone).toEpochSecond() }
    val dayEndSec = remember(activeDate, zone) { activeDate.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L }
    val plannedBedtimeSec = remember(activeDate, zone) { PkSnapshotLoader.bedtimeFor(activeDate, zone) }

    val checkIn = remember(dayKey, strapId, store, context) {
        JournalCheckInDay(
            dayKey,
            read = { day ->
                val merged = JournalIsolation.readMerged(strapId, day, day, store::journal)
                resolveJournalSpellings(merged, loadStrictJournalCatalogItems(context))
                    .filterNot { isDailyNoteQuestion(it.question) }
                    .associate { it.question to JournalAnswer(it.answeredYes, it.numericValue) }
            },
            insert = { day, item, answer -> store.insertDefaultIfAbsent(JOURNAL_DEVICE_ID, day, item, answer, expectedOwner = strapId) },
            write = { day, question, answer ->
                if (answer == null) delete(store, JOURNAL_DEVICE_ID, day, question)
                else write(store, listOf(JournalEntry(JOURNAL_DEVICE_ID, day, question, answer)))
            },
        )
    }

    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    var activeTab by remember { mutableStateOf(JournalTab.CheckIn) }
    var checkInState by remember(impactKey) { mutableStateOf<JournalCheckInState>(JournalCheckInState.Loading) }
    var dailyNoteText by remember(dayKey, strapId) { mutableStateOf<String?>(null) }
    var timingState by remember(dayKey) { mutableStateOf(JournalCheckInTimingState()) }
    var timingRefreshTick by remember { mutableIntStateOf(0) }
    var defaults by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    LaunchedEffect(context) { defaults = withContext(Dispatchers.IO) { JournalRecurringDefaults.load(context) } }
    var busy by remember(dayKey) { mutableStateOf(false) }
    var writeFailed by remember(dayKey, strapId) { mutableStateOf(false) }
    var evaluation by remember(impactKey, activeTab) { mutableStateOf<JournalImpactEvaluation?>(null) }
    var impactFailed by remember(impactKey, activeTab) { mutableStateOf(false) }

    suspend fun loadTimingContext(): JournalCheckInTimingState = withContext(Dispatchers.IO) {
        val coreReady = runCatchingCancellable { CoreRead.open(context); true }.getOrDefault(false)
        val foodLastMeal = if (coreReady) {
            runCatchingCancellable { extractNutritionDaySummary(CoreFood.day(dayKey), dayKey, zone).latestMealEpochSec }.getOrNull()
        } else null
        val biohackTiming = runCatchingCancellable {
            val bioStore = BiohackStoreProvider.get(context)
            if (BuildConfig.ENABLE_DEMO) BiohackStoreProvider.seedSyntheticDemoIfEmpty(bioStore, activeDate)
            bioStore.dosesForWindow(dayStartSec, dayEndSec) to bioStore.metabolicLog(dayKey)
        }.getOrNull()
        JournalCheckInTimingState(biohackTiming?.first.orEmpty(), biohackTiming?.second, foodLastMeal)
    }

    suspend fun refresh(operation: suspend JournalCheckInDay.Edit.() -> Unit = {}) {
        var loadedNote: String? = dailyNoteText
        val loaded = JournalCheckInState.load {
            val (readyState, note) = withContext(Dispatchers.IO) {
                CoreRead.open(context)
                viewModel.repo.ensureSharedJournalHydration()
                val snapshot = checkIn.update(operation)
                val merged = runCatchingCancellable { JournalIsolation.readMerged(strapId, dayKey, dayKey, store::journal) }.getOrDefault(emptyList())
                JournalCheckInState.Ready(snapshot, readCatalog()) to extractDailyNoteText(merged)
            }
            loadedNote = note
            readyState
        }
        checkInState = loaded
        if (loaded is JournalCheckInState.Ready) {
            dailyNoteText = loadedNote
            if (loaded.snapshot.writeFailed) writeFailed = true
        }
    }

    LaunchedEffect(impactKey) { if (impactKey != null) refresh() }
    LaunchedEffect(dayKey, revision, timingRefreshTick) { timingState = loadTimingContext() }
    LaunchedEffect(activeTab, impactKey) {
        if (activeTab != JournalTab.Impact || impactKey == null) return@LaunchedEffect
        try {
            val loaded = withContext(Dispatchers.IO) {
                impactKey.evaluateIfCurrent(::currentImpactKey) { GooseJournalImpactInputs.load(context, impactKey, viewModel) }
            }
            if (impactKey.matches(currentImpactKey())) evaluation = loaded
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            impactFailed = true
        }
    }

    val loadedDay = checkInState as? JournalCheckInState.Ready
    val catalog = remember(loadedDay) { filterStructuredJournalCatalog(loadedDay?.catalog.orEmpty()) }
    val catalogAliasIndex = remember(catalog) { buildJournalCatalogAliasIndex(catalog) }
    val answers = loadedDay?.snapshot?.answers.orEmpty()
    val loadError = (checkInState as? JournalCheckInState.Failed)?.message
    val pending = remember(defaults, catalog, answers) { JournalRecurringDefaults.pending(defaults, catalog, answers.keys) }
    val ready = loadedDay != null && !busy

    fun submit(operation: suspend JournalCheckInDay.Edit.() -> Unit) {
        if (!ready || busy) return
        busy = true; writeFailed = false
        scope.launch { try { refresh(operation) } finally { busy = false } }
    }

    val answersById = remember(answers, catalogAliasIndex) { mapJournalAnswersById(answers, catalogAliasIndex) }
    val loggedCount = remember(catalog, answersById) { countLoggedBehaviorsExcludingDailyNote(catalog, answersById) }

    Column(modifier = Modifier.fillMaxSize().background(tokens.surfaceInstrument).navigationBarsPadding()) {
        Box(
            modifier = Modifier.fillMaxWidth().height(GooseSpacing.S32 + GooseSpacing.S24).padding(horizontal = GooseSpacing.PageEdge),
            contentAlignment = Alignment.CenterStart,
        ) {
            GooseTextDoor(text = "‹ Back", onClick = onBack, modifier = Modifier.align(Alignment.CenterStart))
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Daily Journal", style = GooseType.HeaderTitle)
                Text("$dayKey · $loggedCount of ${catalog.size} logged", style = GooseType.Caption.copy(color = tokens.contentSecondary))
            }
        }
        GooseHairlineDivider()
        GooseUnderlineTabs(items = JOURNAL_TAB_ITEMS, selected = activeTab, onSelect = { activeTab = it })
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (activeTab) {
                JournalTab.CheckIn -> checkInSlot?.invoke(
                    activeDate, today, { activeDate = it }, catalog, answersById, dailyNoteText, defaults, pending,
                    timingState, ready, loadError, writeFailed,
                    { confirmedProposals, caffeineDoses, mealTiming, noteText, saveNote, onFinished ->
                        if (!ready || busy) { onFinished(false); return@invoke }
                        busy = true; writeFailed = false
                        scope.launch {
                            var succeeded = false
                            try {
                                val res = saveCheckInDraft(
                                    context = context, store = store, dayKey = dayKey,
                                    plannedBedtimeSec = timingState.metabolicLog?.bedtimeEpochSec ?: plannedBedtimeSec,
                                    confirmedProposals = confirmedProposals, caffeineDoses = caffeineDoses,
                                    mealTiming = mealTiming, dailyNoteText = noteText, saveDailyNote = saveNote,
                                    metabolicMutex = metabolicMutex,
                                )
                                succeeded = res.isSuccess
                                if (!succeeded) writeFailed = true
                                refresh(); timingRefreshTick++
                            } finally { busy = false; onFinished(succeeded) }
                        }
                    },
                    { submit { applyDefaults(pending, JournalRecurringDefaults.load(context), readCatalog()) } },
                    { question, value -> submit { setBooleanAnswer(question, value, readCatalog()) } },
                    { question, value ->
                        if (!ready || busy) return@invoke
                        busy = true; writeFailed = false
                        scope.launch {
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    runCatchingCancellable {
                                        if (value == null) store.deleteJournal(JOURNAL_DEVICE_ID, dayKey, question)
                                        else store.writeJournal(listOf(JournalEntry(JOURNAL_DEVICE_ID, dayKey, question, true, numericValue = value)))
                                    }
                                }
                                if (result.isFailure) writeFailed = true
                                refresh()
                            } finally { busy = false }
                        }
                    },
                    { question, value -> defaults = JournalRecurringDefaults.set(context, question, value) },
                    onRefineWithCoach,
                )
                JournalTab.Impact -> {
                    if (impactFailed) {
                        GooseStatusStrip(title = "Couldn’t load journal impact", detail = "Reopen Impact to try again.")
                    } else JournalImpactContent(
                        items = evaluation?.items,
                        onOpenCheckIn = { activeTab = JournalTab.CheckIn },
                        onOpenImpactDetail = { canonical, outcome ->
                            val shown = evaluation
                            if (shown != null) scope.launch {
                                val current = currentImpactKey()
                                onOpenImpactDetail(canonical, outcome) { selection.select(shown, current, canonical, outcome) }
                            }
                        },
                    )
                }
            }
        }
    }
}
