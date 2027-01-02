package com.noop

import android.content.Context
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ProcessWriterAdmission.AdmissionResult
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.BehaviourAnswerKind
import com.noop.biohack.BiohackStoreProvider
import com.noop.core.CoreJournal
import com.noop.core.CoreReaderState
import com.noop.core.CoreRuntime
import com.noop.core.CoreUserInputs
import com.noop.core.Result
import com.noop.corebridge.BehavioursAdapter
import com.noop.data.GooseStoreGateway
import com.noop.data.JournalEntry
import com.noop.data.JournalRecurringDefaults
import com.noop.data.JournalStore
import com.noop.domain.GooseSessionClocks
import com.noop.domain.JOURNAL_DEVICE_ID
import com.noop.domain.JournalCatalogItem
import com.noop.domain.JournalGroup
import com.noop.domain.JournalIsolation
import com.noop.domain.JournalKind
import com.noop.domain.encodeJournalCatalog
import com.noop.domain.loadJournalCatalogItems
import com.noop.domain.normJournalKey
import com.noop.readmodel.*
import com.noop.sample.inSample
import com.noop.ui.AppViewModel
import com.noop.ui.BehaviourImpactContent
import com.noop.ui.BehavioursContent
import com.noop.ui.LocalGooseNotices
import com.noop.ui.LocalGooseStrapNow
import com.noop.ui.TrialsContent
import com.noop.ui.behaviourImpactTitle
import com.noop.ui.biohack.rememberDeviceZone
import com.noop.ui.biohack.rememberLogicalToday
import com.noop.ui.canOpenTrialSetup
import com.noop.ui.daytimeline.GooseDayTimelineScreen
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseAnalysisPage
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderDay
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseJournalPage
import com.noop.ui.designsystem.components.GooseLibraryGroup
import com.noop.ui.designsystem.components.GooseLibraryPage
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.isDailyNoteQuestion
import com.noop.ui.journal.LocalJournalTabs
import com.noop.ui.journal.rememberJournalRevision
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.JournalCohortView
import com.noop.ui.presenter.JournalSegment
import com.noop.ui.presenter.LogicalDay
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.TodayCheckIn
import com.noop.ui.today.TodayLogged
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---- Host Projection Mappers (P3-P4-INTERFACE-SPEC) ----

internal fun presentBehaviours(source: BehavioursProjection): BehavioursState = BehavioursState(
    generation = source.generation,
    sourceRevision = source.sourceRevision,
    dayISO = source.dayISO,
    zoneID = source.zoneID,
    source = source.source,
    missingReasons = source.missingReasons,
    orderedIds = source.orderedIds,
    labels = source.labels,
    hiddenIds = source.hiddenIds,
    answers = source.answers,
    answered = source.answered,
    total = source.total,
    derivedIds = source.derivedIds,
    defaultIds = source.defaultIds,
    nextId = source.nextId,
)

internal fun presentBehaviourImpact(source: BehaviourImpactProjection): BehaviourImpactState = BehaviourImpactState(
    generation = source.generation,
    sourceRevision = source.sourceRevision,
    dayISO = source.dayISO,
    zoneID = source.zoneID,
    source = source.outcome,
    lagDays = source.lagDays,
    missingReasons = source.missingReasons,
    questionId = source.questionId,
    exposed = source.exposed,
    comparison = source.comparison,
    effect = source.effect,
    confidence = source.confidence,
    excluded = source.excluded,
    adjustedP = source.adjustedP,
    lower = source.lower,
    upper = source.upper,
    disclosure = source.disclosure,
    trialEligible = source.trialEligible,
)

internal fun presentTrials(source: TrialsProjection): TrialsState = TrialsState(
    generation = source.generation,
    sourceRevision = source.sourceRevision,
    dayISO = source.dayISO,
    zoneID = source.zoneID,
    source = source.source,
    missingReasons = source.missingReasons,
    trialIds = source.trialIds,
    eligibleDays = source.eligibleDays,
    delta = source.delta,
    phases = source.phases,
    protocolIds = source.protocolIds,
    dayKeys = source.dayKeys,
    confounders = source.confounders,
    observations = source.observations,
    lower = source.lower,
    upper = source.upper,
    phaseProgress = source.phaseProgress,
    followingNight = source.followingNight,
    outcomes = source.outcomes,
)

// ---- Host Intent Dispatchers (P3-P4-INTERFACE-SPEC) ----

internal object BehavioursHostDispatcher {
    @Volatile var onBehaviours: ((BehavioursIntent) -> Unit)? = null
    @Volatile var onBehaviourImpact: ((BehaviourImpactIntent) -> Unit)? = null
    @Volatile var onTrials: ((TrialsIntent) -> Unit)? = null
}

internal fun sendBehaviours(intent: BehavioursIntent): Unit {
    BehavioursHostDispatcher.onBehaviours?.invoke(intent)
}

internal fun sendBehaviourImpact(intent: BehaviourImpactIntent): Unit {
    BehavioursHostDispatcher.onBehaviourImpact?.invoke(intent)
}

internal fun sendTrials(intent: TrialsIntent): Unit {
    BehavioursHostDispatcher.onTrials?.invoke(intent)
}

// ---- Durable BehavioursAdapter Session & Admission Binding (Blockers #28, #29, #31, #32) ----

internal data class BehavioursHostSession(
    val isSample: Boolean,
    val isSampleProcess: Boolean,
    val journalDbPath: String,
    val generation: Long,
) {
    /** Session ID for reads (`BehavioursAdapter` resolves DB path directly or via `hostJournalPathProvider`). */
    val readSessionId: String
        get() = if (isSample && !isSampleProcess) "sample" else journalDbPath

    /** Session ID for writes (`"sample"` fails closed with `CoreStoreError.Refused` in sample mode). */
    val writeSessionId: String
        get() = if (isSample) "sample" else journalDbPath
}

internal fun ensureBehavioursAdapterHostBound(context: Context): BehavioursHostSession {
    val appCtx = context.applicationContext ?: context
    val isSampleProc = (appCtx as? NoopApplication)?.isSampleProcess == true
    val isSample = inSample() || JournalStore.isSampleMode(appCtx)
    val dbPath = resolveAdmittedJournalDbPath(appCtx, forceSampleIsolation = isSample)
    val admission = NoopApplication.writerAdmissionOrNull(appCtx)
    val currentGen = admission?.currentGeneration() ?: 0L

    BehavioursAdapter.hostGenerationProvider = { admission?.currentGeneration() ?: 0L }
    BehavioursAdapter.hostJournalPathProvider = { sessionId ->
        val sampleSession = sessionId.equals("sample", ignoreCase = true) || isSample
        resolveAdmittedJournalDbPath(appCtx, forceSampleIsolation = sampleSession)
    }
    // The adapter owns the admitted custom-catalogue replacement and verifies its saved count.
    BehavioursAdapter.hostCustomBehaviourWriter = null
    BehavioursAdapter.hostRecurringDefaultsProvider = { sessionId ->
        if (sessionId.equals("sample", ignoreCase = true) && !isSampleProc) {
            emptyMap()
        } else {
            JournalRecurringDefaults.load(appCtx)
        }
    }
    BehavioursAdapter.hostCatalogJsonProvider = { sessionId ->
        if (sessionId.equals("sample", ignoreCase = true) && !isSampleProc) {
            null
        } else {
            runCatching { encodeJournalCatalog(loadJournalCatalogItems(appCtx)) }.getOrNull()
        }
    }

    return BehavioursHostSession(
        isSample = isSample,
        isSampleProcess = isSampleProc,
        journalDbPath = dbPath,
        generation = currentGen,
    )
}

private fun currentCoreReaderRevision(): Long =
    if (CoreRuntime.available && CoreRuntime.running) {
        CoreRuntime.readerScopeSnapshot().revision
    } else {
        0L
    }

private fun encodeCatalogStoredKey(
    item: JournalCatalogItem,
    recurringDefaults: Map<String, Boolean>,
): String = buildString {
    val canonical = item.canonical.trim()
    append(canonical)
    if (item.hidden) append("|hidden=true")
    val unit = item.kind.unitLabel?.trim()?.takeIf { it.isNotEmpty() }
    val baseDisplay = item.displayName?.trim()?.takeIf { it.isNotEmpty() }
    val resolvedLabel = when {
        item.kind.isNumeric && unit != null -> {
            val stem = baseDisplay ?: BehavioursAdapter.displayLabelFor(canonical)
            if (stem.contains("($unit)")) stem else "$stem ($unit)"
        }
        baseDisplay != null -> baseDisplay
        else -> null
    }
    if (!resolvedLabel.isNullOrBlank()) {
        append("|label=").append(resolvedLabel.replace('|', ' '))
    }
    if (!item.kind.isNumeric) {
        recurringDefaults[normJournalKey(canonical)]?.let { defVal ->
            append("|default=").append(defVal)
        }
    }
}

private suspend fun loadPreparedBehavioursInput(
    context: Context,
    viewModel: AppViewModel,
    activeDate: LocalDate,
    zone: ZoneId,
    nowSec: Long,
    session: BehavioursHostSession,
): Pair<BehavioursRequest, List<JournalCatalogItem>> = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext ?: context
    val dayIso = activeDate.toString()
    val strapId = viewModel.activeStrapId
    val bioStartSec = activeDate.atTime(4, 0).atZone(zone).toEpochSecond()
    val bioEndSec = activeDate.plusDays(1L).atTime(4, 0).atZone(zone).toEpochSecond()

    if (session.isSample && !session.isSampleProcess) {
        val fixture = GooseSampleSandbox.fixtureFor(appCtx, activeDate, zone)
        val customItems = fixture.biohackStore.listCustomBehaviours(activeOnly = false)
            .filterNot { isDailyNoteQuestion(it.prompt) }
            .mapIndexed { idx, rec ->
                JournalCatalogItem(
                    canonical = rec.prompt,
                    displayName = rec.title.ifBlank { rec.prompt },
                    kind = if (rec.answerKind == BehaviourAnswerKind.COUNT) JournalKind.Numeric(rec.unit) else JournalKind.Bool,
                    group = JournalGroup.Other,
                    sortIndex = idx,
                    hidden = !rec.active,
                    custom = true,
                )
            }
        val storedKeys = customItems.map { encodeCatalogStoredKey(it, emptyMap()) }
        val sampleDoses = fixture.biohackStore.dosesForWindow(bioStartSec - 86_400L, bioEndSec + 86_400L)
        val doseFacts = sampleDoses.map { d ->
            BehavioursAdapter.DoseIntakeFact(
                id = d.id,
                compoundId = d.compoundId,
                amount = if (d.doseUnknown) null else d.doseAmount,
                unit = d.doseUnit.symbol,
                takenAtEpochSec = d.takenAtEpochSec,
                utcOffsetSeconds = d.utcOffsetSeconds,
            )
        }
        val derivedDoseIds = BehavioursAdapter.deriveDoseBehaviours(doseFacts, dayIso, zone).map { derived ->
            "${derived.id}|${derived.title}|${derived.provenance}|${derived.detail}"
        }
        val req = BehavioursRequest(
            generation = session.generation,
            sessionId = "sample",
            sourceRevision = currentCoreReaderRevision(),
            nowSec = nowSec,
            dayISO = dayIso,
            zoneID = zone.id,
            union13 = true,
            importedKeys = emptyList(),
            storedKeys = storedKeys,
            nativeKeys = emptyList(),
            numericAnswers = emptyList(),
            doseIds = derivedDoseIds,
        )
        return@withContext req to customItems
    }

    if (CoreReaderState.coreAvailable) {
        runCatching { GooseStoreGateway.openCoreReadBlocking(appCtx) }
    }
    val persistedCatalog = runCatching { loadJournalCatalogItems(appCtx) }
        .getOrDefault(emptyList())
        .filterNot { isDailyNoteQuestion(it.canonical) }
    val recurringDefaults = runCatching { JournalRecurringDefaults.load(appCtx) }.getOrDefault(emptyMap())
    val storedKeys = persistedCatalog.map { encodeCatalogStoredKey(it, recurringDefaults) }

    val reads = viewModel.noopApp.journalReads
    val importedSources = if (CoreReaderState.coreAvailable) {
        runCatching { GooseStoreGateway.readRepoImportedSourceIds(viewModel.repoHandle, strapId) }
            .getOrNull()
            .orEmpty()
    } else {
        emptyList()
    }
    val importedKeys = if (CoreReaderState.coreAvailable && importedSources.isNotEmpty()) {
        runCatching { CoreJournal.distinctQuestions(importedSources, reads).orEmpty() }
            .getOrDefault(emptyList())
            .filterNot(::isDailyNoteQuestion)
    } else {
        emptyList()
    }
    val answeredNativeKeys = if (CoreReaderState.coreAvailable) {
        runCatching { CoreJournal.distinctQuestions(listOf(JOURNAL_DEVICE_ID), reads).orEmpty() }
            .getOrDefault(emptyList())
            .filterNot(::isDailyNoteQuestion)
    } else {
        emptyList()
    }

    val userInputs = CoreUserInputs(appCtx)
    val mergedEntries = if (CoreReaderState.coreAvailable) {
        runCatching { JournalIsolation.readMerged(strapId, dayIso, dayIso, userInputs::journal) }
            .getOrDefault(emptyList())
    } else {
        emptyList()
    }
    fun canonical(question: String): String =
        persistedCatalog.firstOrNull { it.matches(normJournalKey(question)) }?.canonical ?: question
    val structuredEntries = mergedEntries.filterNot { isDailyNoteQuestion(it.question) }

    // Canonical question-keyed answers aligned 1:1 with `nativeKeys` — ZERO meal protein in `numericAnswers` (`Blocker #28`).
    val nativeKeyOrder = ArrayList<String>()
    val seenNativeNorm = HashSet<String>()
    for (candidate in answeredNativeKeys + structuredEntries.map { it.question }) {
        val trimmed = canonical(candidate).trim()
        val norm = normJournalKey(trimmed)
        if (norm.isNotEmpty() && !isDailyNoteQuestion(trimmed) && seenNativeNorm.add(norm)) {
            nativeKeyOrder.add(trimmed)
        }
    }
    val entriesByNorm = LinkedHashMap<String, JournalEntry>()
    for (entry in structuredEntries) {
        val norm = normJournalKey(canonical(entry.question))
        if (entry.deviceId == JOURNAL_DEVICE_ID || norm !in entriesByNorm) {
            entriesByNorm[norm] = entry
        }
    }
    val alignedAnswers: List<Double?> = nativeKeyOrder.map { key ->
        val hit = entriesByNorm[normJournalKey(key)]
        when {
            hit == null -> null
            hit.numericValue != null -> hit.numericValue
            hit.answeredYes -> 1.0
            else -> 0.0
        }
    }

    val windowDoses = runCatching {
        BiohackStoreProvider.openOrNull(appCtx, "behaviours")
            ?.dosesForWindow(bioStartSec - 86_400L, bioEndSec + 86_400L)
            .orEmpty()
    }.getOrDefault(emptyList())
    val doseFacts = windowDoses.map { d ->
        BehavioursAdapter.DoseIntakeFact(
            id = d.id,
            compoundId = d.compoundId,
            amount = if (d.doseUnknown) null else d.doseAmount,
            unit = d.doseUnit.symbol,
            takenAtEpochSec = d.takenAtEpochSec,
            utcOffsetSeconds = d.utcOffsetSeconds,
        )
    }
    val derivedDoseIds = BehavioursAdapter.deriveDoseBehaviours(doseFacts, dayIso, zone).map { derived ->
        "${derived.id}|${derived.title}|${derived.provenance}|${derived.detail}"
    }

    val req = BehavioursRequest(
        generation = session.generation,
        sessionId = session.readSessionId,
        sourceRevision = currentCoreReaderRevision(),
        nowSec = nowSec,
        dayISO = dayIso,
        zoneID = zone.id,
        union13 = true,
        importedKeys = importedKeys,
        storedKeys = storedKeys,
        nativeKeys = nativeKeyOrder,
        numericAnswers = alignedAnswers,
        doseIds = derivedDoseIds,
    )
    req to persistedCatalog
}

// ---- Shared Today Check-In Summary Projection (DC-P3FBW-210, DC-P3FBW-211) ----

internal data class TodayBehaviourCheckInProjection(
    val answeredCount: Int?,
    val totalCount: Int,
    val nextQuestion: JournalCatalogItem?,
    val nextCurrentAnswer: Boolean?,
)

internal fun projectTodayBehaviourCheckIn(
    checkIn: TodayCheckIn?,
    asked: JournalCatalogItem?,
    hasOptimisticTap: Boolean,
    optimisticAnswer: Boolean?,
    minuteOfDay: Int,
): TodayBehaviourCheckInProjection {
    if (checkIn == null) {
        return TodayBehaviourCheckInProjection(
            answeredCount = null,
            totalCount = 0,
            nextQuestion = asked,
            nextCurrentAnswer = if (hasOptimisticTap) optimisticAnswer else null,
        )
    }
    val effectiveAnswers = checkIn.answers.toMutableMap()
    if (asked != null && hasOptimisticTap) {
        val key = normJournalKey(asked.canonical)
        if (optimisticAnswer == null) effectiveAnswers.remove(key) else effectiveAnswers[key] = optimisticAnswer
    }
    val numerator = checkIn.items.count { normJournalKey(it.canonical) in effectiveAnswers }
    val denominator = checkIn.items.size
    val question = asked ?: TodayLogged.question(checkIn.items, effectiveAnswers, minuteOfDay)
    val questionAnswer = question?.let { effectiveAnswers[normJournalKey(it.canonical)] }
    return TodayBehaviourCheckInProjection(
        answeredCount = numerator,
        totalCount = denominator,
        nextQuestion = question,
        nextCurrentAnswer = questionAnswer,
    )
}

// ---- Shared Timing & Protein Reads from FoodDayState (DC-P3FBW-522, DC-P3FBW-523) ----

internal data class BehaviourDayNutritionContext(
    val foodDay: FoodDayState?,
    val lastMealEpochSec: Long?,
    /** Unrounded protein grams (`DC-P3FBW-523`); display boundary alone rounds. */
    val proteinGrams: Double?,
    val timingAvailable: Boolean,
)

internal suspend fun loadBehaviourDayNutritionContext(
    context: Context,
    activeDate: LocalDate,
    zone: ZoneId,
    nowSec: Long,
): BehaviourDayNutritionContext = withContext(Dispatchers.IO) {
    val dayKey = activeDate.toString()
    val foodState = if (JournalStore.isSampleMode(context) && (context.applicationContext as? NoopApplication)?.isSampleProcess != true) {
        val fixture = GooseSampleSandbox.fixtureFor(context, activeDate, zone)
        projectSampleFoodDay(fixture.dayForIso(dayKey)?.foodDay, dayKey, zone)
    } else {
        loadLiveFoodDayState(context, dayKey, zone, nowSec)
    }
    if (foodState == null) {
        BehaviourDayNutritionContext(
            foodDay = null,
            lastMealEpochSec = null,
            proteinGrams = null,
            timingAvailable = false,
        )
    } else {
        BehaviourDayNutritionContext(
            foodDay = foodState,
            lastMealEpochSec = foodState.latestMealEpochSec,
            proteinGrams = foodState.proteinG,
            timingAvailable = true,
        )
    }
}

private fun emptyBehavioursState(
    dayIso: String,
    zoneId: String,
    generation: Long,
    rev: Long,
    missing: List<String> = emptyList(),
) = BehavioursState(
    generation = generation,
    sourceRevision = rev,
    dayISO = dayIso,
    zoneID = zoneId,
    source = null,
    missingReasons = missing,
    orderedIds = emptyList(),
    labels = emptyList(),
    hiddenIds = emptyList(),
    answers = emptyList(),
    answered = 0,
    total = 0,
    derivedIds = emptyList(),
    defaultIds = emptyList(),
    nextId = null,
)

// ---- Journal Behaviours Tab & Pushed Route Hosts (DC-P3FBW-181, DC-P3FBW-198, DC-P3FBW-200, DC-P3FBW-526) ----

@Composable
internal fun BehavioursJournalHost(
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    reselectSignal: Int,
    onActiveDateChanged: (LocalDate) -> Unit,
    onListBound: (LazyListState) -> Unit,
    onSelectDate: (LocalDate) -> Unit,
    onOpenCalendar: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onOpenImpactDetail: (canonical: String, outcome: String, selectionId: String?, day: LocalDate) -> Unit,
    onOpenTrials: () -> Unit,
    onOpenTimeline: (LogicalDay, Long?, Boolean) -> Unit,
) {
    BehavioursHostCore(
        viewModel = viewModel,
        selectedDate = selectedDate,
        asTab = true,
        reselectSignal = reselectSignal,
        onActiveDateChanged = onActiveDateChanged,
        onListBound = onListBound,
        onBack = null,
        onSelectDate = onSelectDate,
        onOpenCalendar = onOpenCalendar,
        onOpenStrapHub = onOpenStrapHub,
        onOpenImpactDetail = onOpenImpactDetail,
        onOpenTrials = onOpenTrials,
        onOpenTimeline = onOpenTimeline,
    )
}

@Composable
internal fun BehavioursRouteHost(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenImpactDetail: (canonical: String, outcome: String, selectionId: String?) -> Unit,
    onOpenTrials: () -> Unit,
    onOpenTimeline: (LogicalDay, Long?, Boolean) -> Unit,
    onSelectSegment: ((JournalSegment) -> Unit)? = null,
) {
    BehavioursHostCore(
        viewModel = viewModel,
        selectedDate = selectedDate,
        asTab = false,
        reselectSignal = 0,
        onActiveDateChanged = {},
        onListBound = {},
        onBack = onBack,
        onSelectDate = {},
        onOpenCalendar = {},
        onOpenStrapHub = {},
        onOpenImpactDetail = { c, o, s, _ -> onOpenImpactDetail(c, o, s) },
        onOpenTrials = onOpenTrials,
        onOpenTimeline = onOpenTimeline,
        onSelectSegment = onSelectSegment,
    )
}

private data class BehaviourListScope(
    val day: LocalDate,
    val zoneId: String,
    val strap: String,
    val reader: String,
    val storeGeneration: Long,
    val sampleGeneration: Long,
)

@Composable
private fun BehavioursHostCore(
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    asTab: Boolean,
    reselectSignal: Int,
    onActiveDateChanged: (LocalDate) -> Unit,
    onListBound: (LazyListState) -> Unit,
    onBack: (() -> Unit)?,
    onSelectDate: (LocalDate) -> Unit,
    onOpenCalendar: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onOpenImpactDetail: (canonical: String, outcome: String, selectionId: String?, day: LocalDate) -> Unit,
    onOpenTrials: () -> Unit,
    onOpenTimeline: (LogicalDay, Long?, Boolean) -> Unit,
    onSelectSegment: ((JournalSegment) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val strapNow = LocalGooseStrapNow.current
    val notices = LocalGooseNotices.current
    val tabs = LocalJournalTabs.current
    val journalRev = rememberJournalRevision()
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    // Session clock & reactive 04:00 logical-day rollover (`DC-OWN-928`, `doses-62`: zero stale today after 04:00).
    val zone = rememberDeviceZone()
    var activeDate by key(selectedDate) { rememberSaveable { mutableStateOf(selectedDate) } }
    val todayEpochDay = rememberLogicalToday { held, now ->
        val current = activeDate.toEpochDay()
        if (current == held || current > now) {
            activeDate = LocalDate.ofEpochDay(now)
        }
    }
    val today = LocalDate.ofEpochDay(todayEpochDay)
    val clock = GooseSessionClocks.current().capture(zone)
    var inPlaceTimelineOpen by rememberSaveable { mutableStateOf(false) }
    var refreshTick by remember { mutableIntStateOf(0) }
    val activeStrap by viewModel.activeStrapIdFlow.collectAsStateWithLifecycle()
    val admission = viewModel.noopApp.writerAdmission
    val sample by admission.sampleSession.collectAsStateWithLifecycle()
    // A journal mutation refreshes rows. Only a change of day, source or session starts another list.
    val listScope = BehaviourListScope(
        activeDate, zone.id, activeStrap ?: viewModel.activeStrapId, GooseStoreGateway.readerScopeToken(),
        admission.currentGeneration(), sample.sessionGeneration,
    )
    val listState = key(listScope) { rememberLazyListState() }
    var catalogSnapshot by remember(listScope) { mutableStateOf<List<JournalCatalogItem>>(emptyList()) }
    var previews by remember(listScope, journalRev, refreshTick) { mutableStateOf<BehaviourImpactPreviews?>(null) }
    var state by remember(listScope) {
        mutableStateOf(emptyBehavioursState(activeDate.toString(), zone.id, 0L, 0L, missing = listOf("loading")))
    }

    LaunchedEffect(reselectSignal) {
        if (reselectSignal > 0) inPlaceTimelineOpen = false
    }
    LaunchedEffect(activeDate) {
        onActiveDateChanged(activeDate)
    }

    LaunchedEffect(listScope, journalRev, refreshTick) {
        val dayIso = activeDate.toString()
        val session = ensureBehavioursAdapterHostBound(context)
        val nutritionCtx = loadBehaviourDayNutritionContext(context, activeDate, zone, clock.epochSec)
        val (req, loadedCatalog) = loadPreparedBehavioursInput(
            context = context,
            viewModel = viewModel,
            activeDate = activeDate,
            zone = zone,
            nowSec = clock.epochSec,
            session = session,
        )
        catalogSnapshot = loadedCatalog
        val loaded = withContext(Dispatchers.IO) {
            try {
                (BehavioursAdapter.behaviours(req) as? Result.Ok)?.value
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
        }
        if (loaded != null) {
            val numeric = loadedCatalog.filter { it.kind.isNumeric }.map { normJournalKey(it.canonical) }.toSet()
            val typedRows = loaded.orderedIds.filter { normJournalKey(it) in numeric }.map { "numeric:$it" }
            val mapped = presentBehaviours(loaded).copy(missingReasons = (loaded.missingReasons + typedRows).distinct())
            state = if (!nutritionCtx.timingAvailable && "timing_unavailable" !in mapped.missingReasons) {
                mapped.copy(missingReasons = mapped.missingReasons + "timing_unavailable")
            } else {
                mapped
            }
            val history = BehavioursAdapter.behaviourImpactPreviews(
                req.copy(sourceRevision = loaded.sourceRevision), loaded.orderedIds,
            )
            previews = (history as? Result.Ok)?.value ?: BehaviourImpactPreviews(null, emptyMap())
        } else {
            previews = BehaviourImpactPreviews(null, emptyMap())
            if (state.dayISO == dayIso && "loading" !in state.missingReasons) return@LaunchedEffect
            state = emptyBehavioursState(
                dayIso = dayIso,
                zoneId = zone.id,
                generation = session.generation,
                rev = currentCoreReaderRevision(),
                missing = buildList {
                    if (CoreReaderState.coreAvailable) add("failed")
                    if (!nutritionCtx.timingAvailable) add("timing_unavailable")
                },
            )
        }
    }

    fun stepTo(next: LocalDate) {
        if (!next.isAfter(today)) {
            activeDate = next
            onSelectDate(next)
        }
    }

    // Only the separate "Day timeline" row embeds a profile. Day clock actions
    // push the 36-hour route and must return directly to the Behaviours list.
    if (inPlaceTimelineOpen) {
        BackHandler { inPlaceTimelineOpen = false }
        GooseDayTimelineScreen(
            selectedDate = activeDate,
            viewModel = viewModel,
            onBack = { inPlaceTimelineOpen = false },
            onOpenSleep = {},
            onOpenJournal = { inPlaceTimelineOpen = false },
            fullScreenLandscape = isLandscape,
        )
        return
    }

    val handleIntent: (BehavioursIntent) -> Unit = { intent ->
        val dayIso = intent.dayISO ?: activeDate.toString()
        val strapSelectionScope = viewModel.activeStrapId.ifBlank { "live" }
        when (intent.action) {
            PageAction.selectDay -> runCatching { LocalDate.parse(dayIso) }.getOrNull()?.let(::stepTo)
            PageAction.openTimeline -> {
                val targetDate = runCatching { LocalDate.parse(dayIso) }.getOrNull() ?: activeDate
                activeDate = targetDate
                onOpenTimeline(LogicalDay(targetDate.toString()), intent.selectedEpochSec, isLandscape)
            }
            PageAction.selectWindow -> {
                when (intent.entityId?.trim()?.lowercase(Locale.US)) {
                    "trials" -> onOpenTrials()
                    "day_clock", "timeline" -> {
                        onOpenTimeline(LogicalDay(activeDate.toString()), intent.selectedEpochSec, isLandscape)
                    }
                }
            }
            PageAction.compare -> {
                val raw = intent.entityId?.trim().orEmpty()
                val questionId = raw.substringBefore('|').trim()
                val outcome = raw.substringAfter('|', "recovery").trim().ifEmpty { "recovery" }
                if (questionId.isNotEmpty()) {
                    onOpenImpactDetail(
                        questionId,
                        outcome,
                        "sel_${strapSelectionScope}_${state.sourceRevision}",
                        activeDate,
                    )
                }
            }
            PageAction.selectItem -> {
                val target = intent.entityId?.trim().orEmpty()
                when {
                    target.equals("trials", ignoreCase = true) -> onOpenTrials()
                    target.equals("day_clock", ignoreCase = true) -> {
                        onOpenTimeline(LogicalDay(activeDate.toString()), intent.selectedEpochSec, isLandscape)
                    }
                    target.isNotEmpty() -> {
                        val isDerivedRow = state.derivedIds.any { it == target || it.startsWith("$target|") }
                        if (isDerivedRow && onSelectSegment != null) {
                            onSelectSegment(JournalSegment.Doses)
                        } else {
                            val cleanQuestion = target.substringBefore('|').trim()
                            onOpenImpactDetail(
                                cleanQuestion,
                                "recovery",
                                "sel_${strapSelectionScope}_${state.sourceRevision}",
                                activeDate,
                            )
                        }
                    }
                }
            }
            PageAction.openQuickNote -> {
                // Inline note composer inside `BehavioursPage` toggles locally without discarding host state.
            }
            // The page owns the inline editor and emits confirm with its completed custom prompt.
            PageAction.edit -> Unit
            PageAction.save, PageAction.confirm, PageAction.delete -> {
                val rawDraft = intent.draftId?.trim().orEmpty()
                val rawEntity = intent.entityId?.trim().orEmpty()
                scope.launch {
                    val session = ensureBehavioursAdapterHostBound(context)
                    if (session.generation != state.generation || intent.generation != session.generation) {
                        notices?.show("Reopen this check-in in the current session.")
                        return@launch
                    }
                    val isApplyDefaults = rawDraft == "apply_defaults" || rawDraft.startsWith("apply_defaults:")
                    val isCustomCreate = rawDraft == "custom:bool" ||
                        rawDraft == "custom:toggle" ||
                        rawDraft == "custom:numeric" ||
                        rawDraft.startsWith("custom:numeric:")
                    val isDailyNote = rawDraft == "clear:note" || rawEntity.equals("daily_note", ignoreCase = true) ||
                        isDailyNoteQuestion(rawEntity) ||
                        rawDraft.startsWith("note:")

                    val (resolvedDraft, canonicalTargets) = when {
                        isApplyDefaults -> {
                            val targets = state.defaultIds.filter { it.isNotBlank() }
                            (rawDraft.ifEmpty { "apply_defaults" }) to targets
                        }
                        isCustomCreate -> {
                            if (rawEntity.isEmpty()) return@launch
                            rawDraft to listOf(rawEntity)
                        }
                        isDailyNote -> {
                            if (intent.action == PageAction.delete || rawDraft == "clear" || rawDraft == "clear:note") {
                                "clear:note" to listOf(BehavioursAdapter.DAILY_NOTE_CANONICAL)
                            } else {
                                val noteDraft = if (rawDraft.startsWith("note:")) rawDraft else "note:$rawDraft"
                                noteDraft to listOf(BehavioursAdapter.DAILY_NOTE_CANONICAL)
                            }
                        }
                        intent.action == PageAction.delete || rawDraft.startsWith("clear") -> {
                            if (rawEntity.isEmpty()) return@launch
                            val matchedItem = catalogSnapshot.firstOrNull { it.matches(normJournalKey(rawEntity)) }
                            val clearMode = when (rawDraft) {
                                "clear:numeric", "clear:bool" -> rawDraft
                                else -> if (matchedItem?.kind?.isNumeric == true) "clear:numeric" else "clear:bool"
                            }
                            clearMode to listOf(rawEntity)
                        }
                        else -> {
                            if (rawEntity.isEmpty()) return@launch
                            if (rawDraft.isEmpty()) return@launch
                            rawDraft to listOf(rawEntity)
                        }
                    }

                    val cmd = CheckInChange(
                        sessionId = session.writeSessionId,
                        generation = session.generation,
                        dayISO = dayIso,
                        zoneID = zone.id,
                        operationId = intent.operationId ?: "checkin-${UUID.randomUUID()}",
                        expectedRevision = state.sourceRevision,
                        draftId = resolvedDraft,
                        canonicalIds = canonicalTargets,
                    )
                    val res = withContext(Dispatchers.IO) {
                        try {
                            BehavioursAdapter.applyCheckIn(cmd)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            null
                        }
                    }
                    if (res is Result.Ok) {
                        if (res.value.unapplied.isNotEmpty()) notices?.show("Some check-in answers could not be saved.")
                        CoreReaderState.noteDataChanged()
                        viewModel.gooseSnapshots.noteLocalMutation()
                        refreshTick++
                    } else {
                        notices?.show("Check-in could not be saved.")
                    }
                }
            }
            PageAction.retry -> refreshTick++
            PageAction.back, PageAction.dismiss -> onBack?.invoke()
            else -> Unit
        }
    }

    LaunchedEffect(activeDate, state) {
        BehavioursHostDispatcher.onBehaviours = handleIntent
    }

    val header = GooseHeader(
        title = if (asTab) "Journal" else "Behaviours",
        back = onBack?.let { GooseAction(label = "Back", run = it) },
        trailing = if (asTab) {
            strapNow?.let { GooseHeaderTrailing.Strap(it.state, it.open) }
                ?: GooseHeaderTrailing.Action(GooseAction(label = "Strap", run = onOpenStrapHub))
        } else {
            GooseHeaderTrailing.None
        },
        day = GooseHeaderDay.of(
            day = activeDate,
            today = today,
            syncedAt = strapNow?.syncedAt,
            now = clock.epochSec,
            zone = zone,
            select = ::stepTo,
            openCalendar = onOpenCalendar,
        ),
    )

    // The route/segment SaveableStateHolder keeps the index and offset while Impact covers the
    // page. Never let the short loading card measure that position and clamp it to its own end.
    key(listScope) {
        val loading = "loading" in state.missingReasons || state.source == "loading"
        val visibleList = if (loading) remember { LazyListState() } else listState
        SideEffect { onListBound(visibleList) }
        GooseJournalPage(
            header = header,
            tabs = { if (asTab) tabs?.invoke() },
            listState = visibleList,
            logged = listOf(
                GooseSection(title = null) {
                    BehavioursContent(state = state, send = handleIntent, previews = previews)
                },
            ),
            related = listOf(
                GooseSection(title = "Analysis and trials") {
                    GooseListRow("Day timeline", GooseRowKind.Link(), Modifier.testTag("behaviours.dayTimeline")) {
                        inPlaceTimelineOpen = true
                    }
                    GooseListRow("Behaviour impact", GooseRowKind.Link(), Modifier.testTag("behaviours.impact")) {
                        val firstQuestion = state.orderedIds.firstOrNull() ?: "Did you read before bed?"
                        val sessionId = viewModel.activeStrapId.ifBlank { "live" }
                        onOpenImpactDetail(firstQuestion, "recovery", "sel_${sessionId}_${state.sourceRevision}", activeDate)
                    }
                    GooseListRow("Trials", GooseRowKind.Link(), Modifier.testTag("behaviours.trials")) {
                        onOpenTrials()
                    }
                    if (!asTab && onSelectSegment != null) {
                        GooseListRow("Open in Journal", GooseRowKind.Link()) {
                            onSelectSegment(JournalSegment.Behaviours)
                        }
                    }
                },
            ),
        )
    }
}

// ---- Behaviour Impact Route Host (DC-P3FBW-184, DC-P3FBW-249) ----

private var pendingPromotedTrialFindingId: String? = null

@Composable
internal fun BehaviourImpactRouteHost(
    route: GooseRoute.JournalEvidence,
    pageDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenDay: (LocalDate) -> Unit,
    onCohortChanged: (JournalCohortView) -> Unit,
    onOpenTrials: () -> Unit,
) {
    val context = LocalContext.current
    val journalRev = rememberJournalRevision()
    val clock = GooseSessionClocks.current().capture()
    val zone = clock.zone
    val strap by viewModel.activeStrapIdFlow.collectAsStateWithLifecycle()
    val activeStrapScope = (strap ?: viewModel.activeStrapId).ifBlank { "live" }
    val admission = viewModel.noopApp.writerAdmission
    val sample by admission.sampleSession.collectAsStateWithLifecycle()
    val scope = BehaviourListScope(
        pageDate, zone.id, activeStrapScope, GooseStoreGateway.readerScopeToken(),
        admission.currentGeneration(), sample.sessionGeneration,
    )
    var activeOutcome by rememberSaveable(route.canonical, route.outcome) { mutableStateOf(route.outcome) }
    var refreshTick by remember { mutableIntStateOf(0) }

    // Validate selection ID belongs to the current session; recompute cleanly if missing or foreign (`DC-P3FBW-250..254`).
    val validatedSelectionId = remember(route.journalSelectionId, activeStrapScope) {
        route.journalSelectionId?.takeIf { sel ->
            !sel.startsWith("sel_") || sel.startsWith("sel_${activeStrapScope}_")
        }
    }

    var state by remember(scope, route.canonical, activeOutcome, journalRev, refreshTick) {
        mutableStateOf(
            BehaviourImpactState(
                generation = 0L,
                sourceRevision = 0L,
                dayISO = pageDate.toString(),
                zoneID = zone.id,
                source = activeOutcome,
                missingReasons = listOf("loading"),
                questionId = route.canonical,
                exposed = 0,
                comparison = 0,
                effect = null,
                confidence = null,
                excluded = 0,
                adjustedP = null,
                lower = null,
                upper = null,
                disclosure = null,
                trialEligible = false,
            ),
        )
    }

    LaunchedEffect(scope, route.canonical, activeOutcome, route.cohort, validatedSelectionId, journalRev, refreshTick) {
        val session = ensureBehavioursAdapterHostBound(context)
        val req = BehaviourImpactRequest(
            generation = session.generation,
            sessionId = session.readSessionId,
            sourceRevision = currentCoreReaderRevision(),
            nowSec = clock.epochSec,
            dayISO = pageDate.toString(),
            zoneID = zone.id,
            questionId = route.canonical,
            outcome = activeOutcome,
            lagDays = BehaviourImpactRequest.FOLLOWING_NIGHT,
            cohortIds = listOfNotNull(route.cohort.wire, validatedSelectionId),
        )
        val loaded = withContext(Dispatchers.IO) {
            try {
                (BehavioursAdapter.behaviourImpact(req) as? Result.Ok)?.value
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
        }
        state = loaded?.let(::presentBehaviourImpact) ?: state.copy(missingReasons = listOf("unavailable"))
    }

    val handle: (BehaviourImpactIntent) -> Unit = { intent ->
        when (intent.action) {
            PageAction.selectWindow -> {
                val targetOutcome = intent.entityId?.trim()?.takeIf { it.isNotEmpty() }
                if (targetOutcome != null && targetOutcome != "timeline" && targetOutcome != "distribution") {
                    activeOutcome = targetOutcome
                } else {
                    val nextMode = if (route.cohort == JournalCohortView.DISTRIBUTION) {
                        JournalCohortView.TIMELINE
                    } else {
                        JournalCohortView.DISTRIBUTION
                    }
                    onCohortChanged(nextMode)
                }
            }
            PageAction.compare -> {
                when (intent.draftId?.trim()?.lowercase(Locale.US)) {
                    "timeline" -> onCohortChanged(JournalCohortView.TIMELINE)
                    "distribution" -> onCohortChanged(JournalCohortView.DISTRIBUTION)
                    else -> {
                        val nextMode = if (route.cohort == JournalCohortView.DISTRIBUTION) {
                            JournalCohortView.TIMELINE
                        } else {
                            JournalCohortView.DISTRIBUTION
                        }
                        onCohortChanged(nextMode)
                    }
                }
            }
            PageAction.selectDay -> {
                val targetDay = intent.dayISO ?: intent.entityId
                targetDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.let(onOpenDay)
            }
            PageAction.selectItem -> {
                if (intent.entityId == "change_behaviour") {
                    onBack()
                } else if (state.trialEligible && intent.draftId?.startsWith("prefill_trial:") == true) {
                    pendingPromotedTrialFindingId = "${state.questionId}|$activeOutcome"
                    onOpenTrials()
                }
            }
            PageAction.start, PageAction.confirm -> {
                pendingPromotedTrialFindingId = if (state.trialEligible) {
                    "${state.questionId}|$activeOutcome"
                } else {
                    null
                }
                onOpenTrials()
            }
            PageAction.retry -> refreshTick++
            PageAction.back, PageAction.dismiss -> onBack()
            else -> Unit
        }
    }
    LaunchedEffect(state) { BehavioursHostDispatcher.onBehaviourImpact = handle }

    GooseAnalysisPage(
        header = GooseHeader(title = behaviourImpactTitle(state.questionId), back = GooseAction(label = "Back", run = onBack)),
        plots = { BehaviourImpactContent(state = state, send = handle) },
    )
}

// ---- Trials Library Route Host (DC-P3FBW-187, DC-P3FBW-266, DC-P3FBW-430) ----

@Composable
internal fun TrialsRouteHost(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenBloodwork: () -> Unit,
    onOpenDoses: () -> Unit,
    onOpenFoodEnergy: (LocalDate) -> Unit,
    @Suppress("UNUSED_PARAMETER") onOpenFoodCapture: (LocalDate) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notices = LocalGooseNotices.current
    val journalRev = rememberJournalRevision()
    val clock = GooseSessionClocks.current().capture()
    val zone = clock.zone
    val initialFinding = remember {
        pendingPromotedTrialFindingId.also { pendingPromotedTrialFindingId = null }
    }
    var selectedTrialId by rememberSaveable { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var state by remember(selectedDate, zone.id) {
        mutableStateOf(
            TrialsState(
                generation = 0L,
                sourceRevision = 0L,
                dayISO = selectedDate.toString(),
                zoneID = zone.id,
                source = null,
                missingReasons = emptyList(),
                trialIds = emptyList(),
                eligibleDays = 0,
                delta = null,
                phases = emptyList(),
                protocolIds = emptyList(),
                dayKeys = emptyList(),
                confounders = emptyList(),
                observations = emptyList(),
                lower = null,
                upper = null,
            ),
        )
    }

    var trialLoaded by remember(selectedDate, zone.id, selectedTrialId) { mutableStateOf(false) }
    LaunchedEffect(selectedDate, zone.id, selectedTrialId, initialFinding, journalRev, refreshTick) {
        trialLoaded = false
        val session = ensureBehavioursAdapterHostBound(context)
        val req = TrialsRequest(
            generation = session.generation,
            sessionId = session.journalDbPath,
            sourceRevision = state.sourceRevision,
            nowSec = clock.epochSec,
            dayISO = selectedDate.toString(),
            zoneID = zone.id,
            trialId = selectedTrialId,
            findingId = initialFinding,
        )
        val loaded = withContext(Dispatchers.IO) {
            try {
                (BehavioursAdapter.trials(req) as? Result.Ok)?.value
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
        }
        if (loaded != null) {
            state = presentTrials(loaded)
            trialLoaded = true
        } else notices?.show("Trials could not be loaded.")
    }

    fun dispatchTrialMutation(intent: TrialsIntent) {
        val rawDraft = intent.draftId?.trim().orEmpty()
        if (rawDraft == "new_trial" || rawDraft.isEmpty()) return
        val isCreatePayload = rawDraft.startsWith("freeze:")
        val resolvedTrialId: String? = if (isCreatePayload) {
            if ("|supersede=" in rawDraft) intent.entityId else null
        } else {
            intent.entityId?.takeIf { it.isNotBlank() } ?: selectedTrialId
        }
        if (!trialLoaded) return
        val displayed = state
        trialLoaded = false
        scope.launch {
            val session = ensureBehavioursAdapterHostBound(context)
            val admission = NoopApplication.writerAdmissionOrNull(context)
            if (admission == null || session.isSample || displayed.generation != session.generation ||
                intent.generation != session.generation
            ) {
                refreshTick++
                notices?.show("Trial changes are unavailable in this session.")
                return@launch
            }
            val cmd = TrialCommand(
                sessionId = session.journalDbPath,
                generation = session.generation,
                dayISO = intent.dayISO ?: selectedDate.toString(),
                zoneID = zone.id,
                operationId = intent.operationId ?: "trial-${UUID.randomUUID()}",
                expectedRevision = displayed.sourceRevision,
                trialId = resolvedTrialId,
                protocolId = resolvedTrialId ?: displayed.protocolIds.firstOrNull() ?: "new-protocol",
                draftId = rawDraft,
            )
            val res = withContext(Dispatchers.IO) {
                try {
                    // Acquire writer admission before the adapter takes the file gate for each JNI call.
                    val admitted = admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, cmd.generation) {
                        BehavioursAdapter.applyTrial(cmd).also { reply ->
                            if (reply is Result.Ok) {
                                admission.recordJournalRevision(reply.value.revision)
                                BiohackMutationSignal.noteCommitted()
                                CoreReaderState.noteDataChanged()
                            }
                        }
                    }
                    if (admitted is AdmissionResult.Executed) admitted.value else null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    null
                }
            }
            if (res is Result.Ok) {
                if (isCreatePayload && res.value.trialId.isNotBlank()) {
                    selectedTrialId = res.value.trialId
                }
                viewModel.gooseSnapshots.noteLocalMutation()
                refreshTick++
            } else {
                refreshTick++
                notices?.show("Trial update could not be confirmed. Check the current trials.")
            }
        }
    }

    val handle: (TrialsIntent) -> Unit = { intent ->
        when (intent.action) {
            PageAction.selectItem -> selectedTrialId = intent.entityId
            PageAction.selectWindow -> when (intent.entityId?.trim()?.lowercase(Locale.US)) {
                "programs", "doses" -> onOpenDoses()
                "bloodwork" -> onOpenBloodwork()
                "food", "food_day" -> onOpenFoodEnergy(selectedDate)
            }
            PageAction.openMealDetail -> onOpenFoodEnergy(selectedDate)
            PageAction.openQuickNote -> {
                // Inline trial day-note toggle inside `TrialsPage` — keep route mounted.
            }
            // Route trial edits (`toggle_confounder:...`) to `BehavioursAdapter.applyTrial` — NEVER Food (`Blocker #29`)!
            PageAction.edit -> dispatchTrialMutation(intent)
            PageAction.start, PageAction.save, PageAction.confirm, PageAction.pause, PageAction.delete -> {
                dispatchTrialMutation(intent)
            }
            PageAction.restore -> {
                val observeIntent = if (intent.draftId.isNullOrBlank()) {
                    intent.copy(draftId = "record_observation:${intent.dayISO ?: selectedDate}")
                } else {
                    intent
                }
                dispatchTrialMutation(observeIntent)
            }
            PageAction.retry -> refreshTick++
            PageAction.back, PageAction.dismiss -> onBack()
            else -> Unit
        }
    }
    LaunchedEffect(state) { BehavioursHostDispatcher.onTrials = handle }

    val listState = rememberLazyListState()
    var showSetup by rememberSaveable(selectedDate, zone.id) { mutableStateOf(false) }
    GooseLibraryPage(
        header = GooseHeader(
            title = "Trials",
            back = GooseAction(label = "Back", run = onBack),
            trailing = GooseHeaderTrailing.Action(
                action = GooseAction("New trial", enabled = state.canOpenTrialSetup) {
                    showSetup = !showSetup
                    if (showSetup) scope.launch { listState.scrollToItem(0) }
                },
                icon = GooseIcon.Plus,
                modifier = Modifier.testTag("biohack.trials.newTrial"),
            ),
        ),
        listState = listState,
        groups = listOf(GooseLibraryGroup(items = listOf("trials_content"))),
        key = { it },
        row = {
            TrialsContent(state = state, send = handle, showSetupPane = showSetup, onSetupChange = { showSetup = it })
        },
        related = listOf(
            GooseSection(title = "Context and records") {
                ReadOnlyFoodDaySummaryRow(
                    selectedDate = selectedDate,
                    zone = zone,
                    onOpenFoodEnergy = { onOpenFoodEnergy(selectedDate) },
                )
                GooseListRow("Blood markers", GooseRowKind.Link(), open = onOpenBloodwork)
                GooseListRow("Doses", GooseRowKind.Link(), open = onOpenDoses)
            },
        ),
    )
}
