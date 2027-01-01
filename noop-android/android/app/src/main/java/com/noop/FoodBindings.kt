package com.noop

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.noop.alarm.PlannedBedtime
import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.format.GooseMissing
import com.noop.concierge.ConciergeNavTarget
import com.noop.core.CoreBiohack
import com.noop.core.CoreBody
import com.noop.core.CoreDietPlan
import com.noop.core.CoreEnergyPlan
import com.noop.core.CoreFood
import com.noop.core.CoreWearerBody
import com.noop.core.CoreStoreError
import com.noop.core.CoreReaderState
import com.noop.core.CoreUserInputs
import com.noop.core.Result
import com.noop.core.runCatchingCancellable
import com.noop.corebridge.FoodAdapter
import com.noop.data.JournalFoodDay
import com.noop.data.JournalSampleSource
import com.noop.data.JournalStore
import com.noop.data.WhoopRepository
import com.noop.domain.GooseSessionClock
import com.noop.domain.GooseSessionClocks
import com.noop.domain.ReadContext
import com.noop.food.FoodDataPrefs
import com.noop.ingest.FoodHealthConnect
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.dismissedTrainingWorkouts
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.readmodel.*
import com.noop.sample.SampleContext
import com.noop.sample.inSample
import com.noop.ui.AppViewModel
import com.noop.ui.DietPlanPage
import com.noop.ui.DietQualityPage
import com.noop.ui.FoodDayPage
import com.noop.ui.FoodEnergyPage
import com.noop.ui.FoodSettingsPage
import com.noop.ui.FoodWeekPage
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.LocalGooseNotices
import com.noop.ui.LocalGooseStrapNow
import com.noop.ui.MealDetailPage
import com.noop.ui.MealEditPage
import com.noop.ui.presenter.JournalPresenter
import com.noop.ui.QuickNotePage
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.rememberDeviceZone
import com.noop.ui.capture.FoodCaptureEntryMode
import com.noop.ui.capture.FoodCaptureLaunch
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.LocalGooseDoorIsActive
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseAnalysisPage
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCapturePage
import com.noop.ui.designsystem.components.GooseDetailPage
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderDay
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseJournalPage
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSettingsPage
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.journal.LocalJournalTabs
import com.noop.ui.journal.rememberJournalRevision
import com.noop.ui.presenter.FoodChild
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.RouteOrigin
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val KEY_FOOD_ONLINE_CONSENT = "food.onlineConsent"

// ---- Host Projection Mappers (P3-P4-INTERFACE-SPEC) ----

internal fun presentFoodDay(source: FoodDayProjection): FoodDayState = FoodDayState(
    generation = source.generation,
    sourceRevision = source.sourceRevision,
    dayISO = source.dayISO,
    zoneID = source.zoneID,
    source = source.source,
    missingReasons = source.missingReasons,
    mealIds = source.mealIds,
    energyKcal = source.energyKcal,
    proteinG = source.proteinG,
    goalKcal = source.goalKcal,
    hasDietPlan = source.hasDietPlan,
    mealTimesSec = source.mealTimesSec,
    fedState = source.fedState,
    traceEpochSec = source.traceEpochSec,
    eatenKcal = source.eatenKcal,
    burnedKcal = source.burnedKcal,
    timeline = source.timeline,
    complete = source.complete,
    undoTokens = source.undoTokens,
    meals = source.meals,
)

internal fun presentFoodCapture(source: FoodCaptureProjection): FoodCaptureState = FoodCaptureState(
    generation = source.generation,
    sourceRevision = source.sourceRevision,
    dayISO = source.dayISO,
    zoneID = source.zoneID,
    source = source.source,
    missingReasons = source.missingReasons,
    draftId = source.draftId,
    barcode = source.barcode,
    requiresConsent = source.requiresConsent,
    canSubmit = source.canSubmit,
    rankedIds = source.rankedIds,
    portionsG = source.portionsG,
    sources = source.sources,
    warnings = source.warnings,
)

internal fun presentQuickNote(source: QuickNoteProjection): QuickNoteState = QuickNoteState(
    generation = source.generation,
    sourceRevision = source.sourceRevision,
    dayISO = source.dayISO,
    zoneID = source.zoneID,
    source = source.source,
    missingReasons = source.missingReasons,
    draftId = source.draftId,
    note = source.note,
    canSubmit = source.canSubmit,
    itemIds = source.itemIds,
    itemKinds = source.itemKinds,
    evidenceLabels = source.evidenceLabels,
    unrecognised = source.unrecognised,
)

internal fun presentMealEdit(source: MealEditProjection): MealEditState = MealEditState(
    generation = source.generation,
    sourceRevision = source.sourceRevision,
    dayISO = source.dayISO,
    zoneID = source.zoneID,
    source = source.source,
    missingReasons = source.missingReasons,
    mealId = source.mealId,
    revision = source.revision,
    title = source.title,
    kcal = source.kcal,
    fieldErrors = source.fieldErrors,
)

internal fun presentMealDetail(source: MealDetailProjection): MealDetailState = MealDetailState(
    generation = source.generation,
    sourceRevision = source.sourceRevision,
    dayISO = source.dayISO,
    zoneID = source.zoneID,
    source = source.source,
    missingReasons = source.missingReasons,
    mealId = source.mealId,
    title = source.title,
    kcal = source.kcal,
    proteinG = source.proteinG,
    entryIds = source.entryIds,
    historyIds = source.historyIds,
    channels = source.channels,
    capabilities = source.capabilities,
)

internal fun presentFoodWeek(source: FoodWeekProjection): FoodWeekState = FoodWeekState(
    generation = source.generation,
    sourceRevision = source.sourceRevision,
    dayISO = source.dayISO,
    zoneID = source.zoneID,
    source = source.source,
    missingReasons = source.missingReasons,
    days = source.days,
    kcal = source.kcal,
    measuredDays = source.measuredDays,
    meanKcal = source.meanKcal,
    burnKcal = source.burnKcal,
    targetsKcal = source.targetsKcal,
    hasDietPlan = source.hasDietPlan,
    complete = source.complete,
    openDayISO = source.openDayISO,
    cutoffSec = source.cutoffSec,
)

internal fun presentFoodEnergy(source: FoodEnergyProjection): FoodEnergyState = FoodEnergyState(
    generation = source.generation,
    sourceRevision = source.sourceRevision,
    dayISO = source.dayISO,
    zoneID = source.zoneID,
    source = source.source,
    missingReasons = source.missingReasons,
    consumedKcal = source.consumedKcal,
    // Compare logged intake with elapsed burn. The full-day forecast has its own row.
    expendedKcal = source.measuredKcal,
    balanceKcal = source.measuredKcal?.let { source.consumedKcal?.minus(it) },
    rate = source.rate,
    measuredKcal = source.measuredKcal,
    predictedKcal = source.predictedKcal,
    coverage = source.dayCoverage,
    formulaTdeeKcal = source.formulaTdeeKcal,
    hasDietPlan = source.hasDietPlan,
    sourceLabel = source.sourceLabel,
    traceEpochSec = source.traceEpochSec,
    eatenKcal = source.eatenKcal,
    burnedKcal = source.burnedKcal,
    timeline = source.timeline,
    assumptions = source.assumptions,
    bands = source.bands,
)

internal fun presentDietPlan(source: DietPlanProjection): DietPlanState = DietPlanState(
    generation = source.generation,
    sourceRevision = source.sourceRevision,
    dayISO = source.dayISO,
    zoneID = source.zoneID,
    source = source.source,
    missingReasons = source.missingReasons,
    revision = source.revision,
    targetKcal = source.targetKcal,
    changePending = source.changePending,
    advice = source.advice,
    trainingGoals = source.trainingGoals,
    weighInsKg = source.weighInsKg,
    weeklyChangeKg = source.weeklyChangeKg,
)

internal fun presentDietQuality(source: DietQualityProjection): DietQualityState = DietQualityState(
    generation = source.generation,
    sourceRevision = source.sourceRevision,
    dayISO = source.dayISO,
    zoneID = source.zoneID,
    source = source.source,
    missingReasons = source.missingReasons,
    daysMeasured = source.daysMeasured,
    ahei = source.ahei,
    usesDefaults = source.usesDefaults,
    parts = DietComponent.entries.map { id ->
        source.parts.singleOrNull { it.component == id } ?: DietScorePart(
            id, null, null,
            if (source.missingReasons.any { it.startsWith("too_few_days:") }) ScoreGap.tooFewDays else ScoreGap.unavailable,
        )
    },
    processedShare = source.processedShare,
    nutrients = source.nutrients,
    nutrientLoggedDays = source.nutrientLoggedDays,
    weekNeeded = source.weekNeeded,
    today = source.today,
)

internal fun presentFoodSettings(source: FoodSettingsProjection): FoodSettingsState = FoodSettingsState(
    generation = source.generation,
    sourceRevision = source.sourceRevision,
    dayISO = source.dayISO,
    zoneID = source.zoneID,
    source = source.source,
    missingReasons = source.missingReasons,
    consent = source.consent,
    metric = source.metric,
    revision = source.revision,
    packCounts = source.packCounts,
    countries = source.countries,
    pinnedNutrients = source.pinnedNutrients,
    online = source.online,
    estimates = source.estimates,
    writeBack = source.writeBack,
)

// ---- Host Intent Dispatchers (P3-P4-INTERFACE-SPEC) ----

internal object FoodHostDispatcher {
    @Volatile var onFoodDay: ((FoodDayIntent) -> Unit)? = null
    @Volatile var onFoodCapture: ((FoodCaptureIntent) -> Unit)? = null
    @Volatile var onQuickNote: ((QuickNoteIntent) -> Unit)? = null
    @Volatile var onMealEdit: ((MealEditIntent) -> Unit)? = null
    @Volatile var onMealDetail: ((MealDetailIntent) -> Unit)? = null
    @Volatile var onFoodWeek: ((FoodWeekIntent) -> Unit)? = null
    @Volatile var onFoodEnergy: ((FoodEnergyIntent) -> Unit)? = null
    @Volatile var onDietPlan: ((DietPlanIntent) -> Unit)? = null
    @Volatile var onDietQuality: ((DietQualityIntent) -> Unit)? = null
    @Volatile var onFoodSettings: ((FoodSettingsIntent) -> Unit)? = null
}

internal fun sendFoodDay(intent: FoodDayIntent): Unit {
    FoodHostDispatcher.onFoodDay?.invoke(intent)
}

internal fun sendFoodCapture(intent: FoodCaptureIntent): Unit {
    FoodHostDispatcher.onFoodCapture?.invoke(intent)
}

internal fun sendQuickNote(intent: QuickNoteIntent): Unit {
    FoodHostDispatcher.onQuickNote?.invoke(intent)
}

internal fun sendMealEdit(intent: MealEditIntent): Unit {
    FoodHostDispatcher.onMealEdit?.invoke(intent)
}

internal fun sendMealDetail(intent: MealDetailIntent): Unit {
    FoodHostDispatcher.onMealDetail?.invoke(intent)
}

internal fun sendFoodWeek(intent: FoodWeekIntent): Unit {
    FoodHostDispatcher.onFoodWeek?.invoke(intent)
}

internal fun sendFoodEnergy(intent: FoodEnergyIntent): Unit {
    FoodHostDispatcher.onFoodEnergy?.invoke(intent)
}

internal fun sendDietPlan(intent: DietPlanIntent): Unit {
    FoodHostDispatcher.onDietPlan?.invoke(intent)
}

internal fun sendDietQuality(intent: DietQualityIntent): Unit {
    FoodHostDispatcher.onDietQuality?.invoke(intent)
}

internal fun sendFoodSettings(intent: FoodSettingsIntent): Unit {
    FoodHostDispatcher.onFoodSettings?.invoke(intent)
}

// ---- Durable FoodAdapter Session & Storage Binding (Blockers #21, #32) ----

internal fun resolveAdmittedJournalDbPath(context: Context, forceSampleIsolation: Boolean = false): String {
    val appCtx = context.applicationContext ?: context
    val isSampleProc = (appCtx as? NoopApplication)?.isSampleProcess == true
    val useSandboxWrap = (forceSampleIsolation || JournalStore.isSampleMode(appCtx)) && !isSampleProc
    return if (useSandboxWrap) {
        SampleContext.of(appCtx).getDatabasePath(BiohackStoreProvider.DEFAULT_DB_NAME).absolutePath
    } else {
        CoreBiohack.defaultDbPath(appCtx)
    }
}

private fun isSampleFoodSessionKey(sessionId: String): Boolean =
    sessionId.equals("sample", ignoreCase = true) || sessionId.startsWith("sample:", ignoreCase = true)

private fun foodSessionKey(appCtx: Context): String =
    if (inSample() || JournalStore.isSampleMode(appCtx)) "sample" else "live"

internal fun ensureFoodAdapterHostBound(context: Context): Pair<String, Long> {
    val appCtx = context.applicationContext ?: context
    val isSampleProc = (appCtx as? NoopApplication)?.isSampleProcess == true
    val sessionKey = foodSessionKey(appCtx)
    val admission = NoopApplication.writerAdmissionOrNull(appCtx)
    val currentGen = admission?.currentGeneration() ?: 0L

    FoodAdapter.hostGenerationProvider = { admission?.currentGeneration() ?: 0L }
    FoodAdapter.hostJournalPathProvider = { sessionId ->
        val sampleSession = isSampleFoodSessionKey(sessionId)
        if (!sampleSession) {
            CoreFood.journal?.invoke()?.path
        } else {
            resolveAdmittedJournalDbPath(appCtx, forceSampleIsolation = true)
        }
    }
    FoodAdapter.hostPlanReader = { sessionId ->
        if (isSampleFoodSessionKey(sessionId) == isSampleProc) NoopPrefs.of(appCtx).getString(CoreDietPlan.KEY, null) else null
    }
    FoodAdapter.hostFixedGoalReader = { sessionId ->
        if (isSampleFoodSessionKey(sessionId) == isSampleProc) JournalStore.fixedFoodGoalKcal(appCtx) else null
    }
    FoodAdapter.hostPlanWriter = { sessionId, planJson ->
        if (isSampleFoodSessionKey(sessionId)) {
            false
        } else {
            val editor = NoopPrefs.of(appCtx).edit()
            if (planJson == null) {
                editor.remove(CoreDietPlan.KEY)
            } else {
                editor.putString(CoreDietPlan.KEY, planJson)
            }
            editor.commit()
        }
    }
    FoodAdapter.hostWeightWriter = { sessionId, _, kg ->
        if (isSampleFoodSessionKey(sessionId) || !kg.isFinite() || kg <= 0.0) {
            false
        } else {
            runCatching {
                CoreUserInputs.ensure(appCtx)
                CoreBody.logWeight(kg)
            }.getOrDefault(false)
        }
    }
    FoodAdapter.hostSettingsReader = { sessionId ->
        val sampleSession = isSampleFoodSessionKey(sessionId)
        if (sampleSession && !isSampleProc) {
            FoodAdapter.HostSettingsSnapshot(
                consent = false,
                metric = true,
                pinnedNutrients = FoodDataPrefs.DEFAULT_PINNED_NUTRIENTS,
                countries = listOf("DE", "US"),
                online = false,
                estimates = false,
                writeBack = false,
            )
        } else {
            val rawPrefs = NoopPrefs.of(appCtx)
            val foodPrefs = FoodDataPrefs(appCtx)
            val consent = !sampleSession && rawPrefs.getBoolean(
                KEY_FOOD_ONLINE_CONSENT,
                foodPrefs.mode == FoodDataPrefs.ONLINE,
            )
            val online = consent && (foodPrefs.unknownBarcodesOnline || foodPrefs.mode == FoodDataPrefs.ONLINE)
            FoodAdapter.HostSettingsSnapshot(
                consent = consent,
                metric = UnitPrefs.system(appCtx) == UnitSystem.METRIC,
                pinnedNutrients = foodPrefs.pinnedNutrients,
                countries = foodPrefs.countries,
                online = online,
                estimates = consent && foodPrefs.estimateMissing,
                writeBack = !sampleSession && foodPrefs.writeHealth,
            )
        }
    }
    FoodAdapter.hostSettingsWriter = { sessionId, next ->
        if (isSampleFoodSessionKey(sessionId)) {
            false
        } else {
            val currentMode = FoodDataPrefs(appCtx).mode
            val resolvedConsent = next.consent
            val resolvedOnline = resolvedConsent && next.online
            val resolvedMode = when {
                !resolvedConsent && currentMode == FoodDataPrefs.ONLINE -> FoodDataPrefs.NONE
                resolvedOnline -> FoodDataPrefs.ONLINE
                currentMode == FoodDataPrefs.ONLINE && !resolvedOnline -> FoodDataPrefs.NONE
                else -> currentMode
            }
            val cleanedPins = next.pinnedNutrients
                .filter { it.isNotBlank() }
                .distinct()
                .takeLast(FoodDataPrefs.MAX_PINNED_NUTRIENTS)
            val cleanedCountries = next.countries
                .filter { it.isNotBlank() }
                .sorted()
            NoopPrefs.of(appCtx).edit()
                .putBoolean(KEY_FOOD_ONLINE_CONSENT, resolvedConsent)
                .putString(FoodDataPrefs.KEY_MODE, resolvedMode)
                .putBoolean(FoodDataPrefs.KEY_UNKNOWN_BARCODES_ONLINE, resolvedOnline)
                .putBoolean(FoodDataPrefs.KEY_ESTIMATE_MISSING, resolvedConsent && next.estimates)
                .putBoolean(FoodHealthConnect.PREF_WRITE, next.writeBack)
                .putString(FoodDataPrefs.KEY_PINNED_NUTRIENTS, cleanedPins.joinToString(","))
                .putString(FoodDataPrefs.KEY_COUNTRIES, cleanedCountries.joinToString(","))
                .putString(NoopPrefs.KEY_UNIT_SYSTEM, if (next.metric) UnitSystem.METRIC.raw else UnitSystem.IMPERIAL.raw)
                .commit()
        }
    }

    return sessionKey to currentGen
}

// ---- Shared Sample & Live FoodDayState Loaders (TodayUiState & BehavioursBindings) ----

/**
 * Pure sample-mode nutrition projection (`DC-P3FBW-426`).
 * Disallows stores on the sample path and preserves fixed day and zone.
 */
internal fun projectSampleFoodDay(
    day: JournalFoodDay?,
    dayKey: String,
    zone: ZoneId,
    generation: Long = 0L,
    sourceRevision: Long = 0L,
): FoodDayState? {
    if (day == null) return null
    val resolvedDay = day.day.ifBlank { dayKey }
    val mealSummaries = day.meals.mapIndexed { idx, meal ->
        val latestEntryTs = meal.entries.mapNotNull { it.loggedAt.takeIf { ts -> ts > 0L } }.maxOrNull()
        val effectiveTs = latestEntryTs ?: meal.start.takeIf { it > 0L } ?: 0L
        val kcal = (meal.totals["energy_kcal"] ?: meal.entries.sumOf { it.totals["energy_kcal"] ?: 0.0 })
            .takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val protein = (meal.totals["protein_g"] ?: meal.entries.sumOf { it.totals["protein_g"] ?: 0.0 })
            .takeIf { it.isFinite() && it >= 0.0 }
        val carbs = (meal.totals["carbs_g"] ?: meal.entries.sumOf { it.totals["carbs_g"] ?: 0.0 })
            .takeIf { it.isFinite() && it >= 0.0 }
        val fat = (meal.totals["fat_g"] ?: meal.entries.sumOf { it.totals["fat_g"] ?: 0.0 })
            .takeIf { it.isFinite() && it >= 0.0 }
        val names = meal.entries.map { it.name.trim() }.filter { it.isNotEmpty() }.distinct()
        val title = when {
            names.isEmpty() -> meal.kind.ifBlank { "Meal" }
            names.size <= 2 -> names.joinToString(", ")
            else -> "${names[0]}, ${names[1]} +${names.size - 2}"
        }
        val id = meal.entries.firstOrNull()?.id?.takeIf { it.isNotBlank() } ?: "sample_meal_${resolvedDay}_$idx"
        FoodMealSummary(
            id = id,
            title = title,
            epochSec = effectiveTs,
            kcal = kcal,
            proteinG = protein,
            carbsG = carbs,
            fatG = fat,
            slot = meal.kind.ifBlank { null },
        )
    }.sortedBy { it.epochSec }

    val totalKcal = (day.totals["energy_kcal"] ?: mealSummaries.sumOf { it.kcal }).takeIf { it.isFinite() && it >= 0.0 }
        ?: day.otherKcal?.takeIf { it.isFinite() && it > 0.0 }
    val proteinG = (day.totals["protein_g"] ?: mealSummaries.sumOf { it.proteinG ?: 0.0 }).takeIf { it.isFinite() && it >= 0.0 }

    var running = 0.0
    val traceSec = mutableListOf<Long>()
    val eatenSeries = mutableListOf<Double?>()
    for (meal in mealSummaries) {
        if (meal.epochSec > 0L) {
            running += meal.kcal
            traceSec += meal.epochSec
            eatenSeries += running
        }
    }

    return FoodDayState(
        generation = generation,
        sourceRevision = sourceRevision,
        dayISO = resolvedDay,
        zoneID = zone.id,
        source = day.otherSource?.takeIf { it.isNotBlank() } ?: "sample",
        missingReasons = emptyList(),
        mealIds = mealSummaries.map { it.id },
        energyKcal = totalKcal,
        proteinG = proteinG,
        goalKcal = null,
        mealTimesSec = mealSummaries.map { it.epochSec.takeIf { ts -> ts > 0L } },
        fedState = emptyList(),
        traceEpochSec = traceSec,
        eatenKcal = eatenSeries,
        burnedKcal = emptyList(),
        complete = true,
        undoTokens = emptyList(),
        meals = mealSummaries,
    )
}

/** The active reader supplies the device. Discard a result if the strap or store changes mid-read. */
internal suspend fun <T> withFoodEnergyProfile(
    context: Context,
    read: suspend (FoodAdapter.EnergyProfile?) -> T?,
): T? = withContext(Dispatchers.IO) {
    val before = CoreReaderState.readerScopeSnapshot()
    val profile = runCatchingCancellable {
        CoreWearerBody.read()?.let { body ->
            FoodAdapter.EnergyProfile(
                weightKg = body.weightKg,
                heightCm = body.heightCm,
                ageYears = body.ageYears,
                maxHR = ProfileStore.from(context).refreshHrMax()?.bpm?.takeIf { it > 0 },
                sex = body.sex,
                formulaLog = CoreEnergyPlan.formulaLog(context),
                dismissedWorkouts = dismissedTrainingWorkouts(context),
                activity = CoreEnergyPlan.activity(context),
            )
        }
    }.getOrNull()
    val value = read(profile)
    val after = CoreReaderState.readerScopeSnapshot()
    value.takeIf { before.scope == after.scope && before.generation == after.generation }
}

/** A logged, planned or usual bedtime, never the assumed 23:00 fallback. */
internal fun foodBedtimeSec(context: Context, day: LocalDate, zone: ZoneId): Long? = runCatchingCancellable {
    val logged = BiohackStoreProvider.read(context, "Food bedtime") { it.metabolicLog(day.toString())?.bedtimeEpochSec }.orNull()
    PlannedBedtime.of(context, day, zone, logged).known
}.getOrNull()

/**
 * Shared live `FoodDayState` loader (`DC-P3FBW-427`, `DC-P3FBW-522`).
 * Calls `FoodAdapter.foodDay` off-main, separates admission `generation` from data `sourceRevision`,
 * discards stale revisions, and propagates `CancellationException`.
 */
internal suspend fun loadLiveFoodDayState(
    context: Context,
    dayKey: String,
    zone: ZoneId,
    nowEpochSec: Long,
): FoodDayState? = withContext(Dispatchers.IO) {
    if (!CoreReaderState.coreAvailable) return@withContext null
    val date = runCatching { LocalDate.parse(dayKey) }.getOrNull() ?: return@withContext null
    val window = BiologicalDayWindow.of(date, zone)
    repeat(2) {
        val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
        if (isSampleFoodSessionKey(sessionKey) && !inSample()) {
            val fixture = JournalPresenter.sampleSourceOrNull(context, date, zone)
            return@withContext projectSampleFoodDay(fixture?.foodDay(dayKey), dayKey, zone, generation)
        }
        val before = CoreReaderState.dataRevision.value
        val request = FoodDayRequest(
            generation = generation,
            sessionId = sessionKey,
            sourceRevision = FoodAdapter.currentRevision(),
            nowSec = nowEpochSec,
            dayISO = dayKey,
            zoneID = zone.id,
            fromSec = window.startEpochSec,
            throughSec = window.endEpochSec,
        )
        val state = runCatchingCancellable {
            withFoodEnergyProfile(context) { profile ->
                val timed = request.copy(bedtimeSec = foodBedtimeSec(context, date, zone))
                (FoodAdapter.foodDay(timed, profile) as? Result.Ok)?.value?.let(::presentFoodDay)
            }
        }.getOrNull()
        if (CoreReaderState.dataRevision.value == before) return@withContext state
    }
    null
}

/**
 * Unified meal write-back preference updater shared by `SettingsScreen.kt` (`DC-P3FBW-177`) and `FoodSettingsPage`.
 */
internal suspend fun syncMealWriteBackPreference(
    context: Context,
    enabled: Boolean,
    dayIso: String = GooseSessionClocks.current().capture().logicalDay.toString(),
    zoneId: String = GooseSessionClocks.current().zone.id,
) = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext ?: context
    val (sessionKey, generation) = ensureFoodAdapterHostBound(appCtx)
    if (isSampleFoodSessionKey(sessionKey)) return@withContext
    if (CoreReaderState.coreAvailable) {
        val cmd = FoodSettingChange(
            sessionId = sessionKey,
            generation = generation,
            dayISO = dayIso,
            zoneID = zoneId,
            operationId = "writeBack-${UUID.randomUUID()}",
            expectedRevision = FoodAdapter.currentRevision(),
            draftId = "writeBack=$enabled",
        )
        try {
            FoodAdapter.applyFoodSetting(cmd)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            Unit
        }
    }
}

private enum class FoodSubpage {
    None,
    Week,
    Energy,
    Plan,
    Quality,
    Settings,
    QuickNote,
    MealDetail,
    MealEdit,
}

private enum class ExplicitFoodDestination {
    Day,
    Week,
    Energy,
    Plan,
    Quality,
    Settings,
    QuickNote,
    CaptureMain,
    CaptureBarcode,
    CapturePhoto,
    CaptureVoice,
}

private fun classifyFoodDestination(raw: String?): ExplicitFoodDestination? {
    val token = raw?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return null
    return when (token) {
        "day", "food_day" -> ExplicitFoodDestination.Day
        "week", "food_week", "7d", "seven_days" -> ExplicitFoodDestination.Week
        "energy", "food_energy", "energy_burned" -> ExplicitFoodDestination.Energy
        "plan", "diet_plan", "targets", "set_targets" -> ExplicitFoodDestination.Plan
        "quality", "diet_quality" -> ExplicitFoodDestination.Quality
        "settings", "food_settings" -> ExplicitFoodDestination.Settings
        "quick_note", "quicknote", "note" -> ExplicitFoodDestination.QuickNote
        "capture", "food_capture", "log_food", "add_meal", "caffeine" -> ExplicitFoodDestination.CaptureMain
        "barcode", "scan_barcode" -> ExplicitFoodDestination.CaptureBarcode
        "photo", "camera", "label", "label_ocr" -> ExplicitFoodDestination.CapturePhoto
        "voice", "dictate" -> ExplicitFoodDestination.CaptureVoice
        else -> null
    }
}

private fun resolveCaptureMode(dest: ExplicitFoodDestination): FoodCaptureEntryMode = when (dest) {
    ExplicitFoodDestination.CaptureBarcode ->
        FoodCaptureEntryMode.entries.firstOrNull { it.name.equals("Barcode", ignoreCase = true) }
            ?: FoodCaptureEntryMode.Main
    ExplicitFoodDestination.CapturePhoto -> FoodCaptureEntryMode.LabelOcr
    ExplicitFoodDestination.CaptureVoice -> FoodCaptureEntryMode.Voice
    else -> FoodCaptureEntryMode.Main
}

private suspend fun applyFoodDayChange(
    context: Context,
    state: FoodDayState,
    intent: FoodDayIntent,
): Boolean = withContext(Dispatchers.IO) {
    val (session, generation) = ensureFoodAdapterHostBound(context)
    if (session == "sample" || generation != state.generation || intent.generation != generation) {
        return@withContext false
    }
    try {
        if (intent.action == PageAction.undo) {
            val token = intent.entityId ?: intent.operationId ?: return@withContext false
            if (token !in state.undoTokens) return@withContext false
            return@withContext FoodAdapter.undoFoodOperation(
                sessionId = session,
                generation = generation,
                dayISO = state.dayISO,
                zoneID = state.zoneID,
                operationId = "undo-${UUID.randomUUID()}",
                expectedRevision = state.sourceRevision,
                undoToken = token,
            ) is Result.Ok
        }

        val target = intent.entityId?.takeIf { it.isNotBlank() } ?: return@withContext false
        if (intent.action == PageAction.confirm && target == "day_complete") {
            if (FoodAdapter.currentRevision() != state.sourceRevision) return@withContext false
            val complete = intent.draftId?.toBooleanStrictOrNull() ?: !state.complete
            CoreDietPlan.setDayComplete(state.dayISO, complete)
            return@withContext CoreDietPlan.isDayComplete(state.dayISO) == complete
        }

        val repeat = intent.action == PageAction.confirm
        FoodAdapter.applyMealAction(
            MealActionRequest(
                sessionId = session,
                generation = generation,
                dayISO = state.dayISO,
                zoneID = state.zoneID,
                operationId = intent.operationId ?: "meal-${UUID.randomUUID()}",
                expectedRevision = state.sourceRevision,
                mealId = target,
                action = if (repeat) MealAction.repeatMeal else MealAction.remove,
                targetDayISO = if (repeat) intent.dayISO ?: state.dayISO else null,
            ),
        ) is Result.Ok
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}

private fun emptyFoodDayState(dayIso: String, zoneId: String, generation: Long, rev: Long, missing: List<String> = emptyList()) = FoodDayState(
    generation = generation,
    sourceRevision = rev,
    dayISO = dayIso,
    zoneID = zoneId,
    source = null,
    missingReasons = missing,
    mealIds = emptyList(),
    energyKcal = null,
    proteinG = null,
    goalKcal = null,
    mealTimesSec = emptyList(),
    fedState = emptyList(),
    traceEpochSec = emptyList(),
    eatenKcal = emptyList(),
    burnedKcal = emptyList(),
    complete = false,
    undoTokens = emptyList(),
)

// ---- Journal Food Tab Host (DC-P3FBW-003, DC-P3FBW-017) ----

@Composable
internal fun FoodDayJournalHost(
    allowLocalBack: Boolean,
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    today: LocalDate,
    reselectSignal: Int,
    onActiveDateChanged: (LocalDate) -> Unit,
    listState: LazyListState,
    onSelectDate: (LocalDate) -> Unit,
    @Suppress("UNUSED_PARAMETER") onShowUndo: (UndoableCommitReceipt) -> Unit,
    onOpenCalendar: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onOpenChild: (LocalDate, FoodChild) -> Unit,
    onOpenCapture: (LocalDate, FoodCaptureEntryMode, FoodCaptureLaunch?) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val strapNow = LocalGooseStrapNow.current
    val notices = LocalGooseNotices.current
    val tabs = LocalJournalTabs.current
    val journalRev = rememberJournalRevision()
    val zone = rememberDeviceZone()
    // GooseRoot owns the 04:00 rollover and restores the selection with the router.
    val activeDate = selectedDate
    val clock = GooseSessionClocks.current().capture(zone)
    var subpage by rememberSaveable { mutableStateOf(FoodSubpage.None) }
    var selectedMealId by rememberSaveable { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var state by remember(activeDate, zone.id) {
        mutableStateOf(emptyFoodDayState(activeDate.toString(), zone.id, 0L, 0L, missing = listOf("loading")))
    }

    // Restoring the Journal after a push must not replay an earlier dock tap.
    var handledReselect by rememberSaveable { mutableIntStateOf(reselectSignal) }
    LaunchedEffect(reselectSignal) {
        if (reselectSignal > 0 && reselectSignal != handledReselect) subpage = FoodSubpage.None
        handledReselect = reselectSignal
    }
    LaunchedEffect(activeDate) {
        onActiveDateChanged(activeDate)
    }

    LaunchedEffect(activeDate, zone.id, journalRev, refreshTick) {
        val dayIso = activeDate.toString()
        val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
        val loaded = if (isSampleFoodSessionKey(sessionKey) && !CoreReaderState.coreAvailable) {
            null
        } else {
            loadLiveFoodDayState(context, dayIso, zone, clock.epochSec)
        }
        if (loaded != null) {
            state = loaded
        } else if (state.dayISO != dayIso || "loading" in state.missingReasons) {
            // Preserve any already-populated FoodDayState on transient read failure (`Blocker #13`).
            state = emptyFoodDayState(
                dayIso = dayIso,
                zoneId = zone.id,
                generation = generation,
                rev = FoodAdapter.currentRevision(),
                missing = if (CoreReaderState.coreAvailable) listOf("failed") else emptyList(),
            )
        }
    }

    fun stepTo(next: LocalDate) {
        if (!next.isAfter(today)) onSelectDate(next)
    }

    fun dispatchDestination(dest: ExplicitFoodDestination) {
        when (dest) {
            ExplicitFoodDestination.Day -> subpage = FoodSubpage.None
            ExplicitFoodDestination.Week -> subpage = FoodSubpage.Week
            ExplicitFoodDestination.Energy -> onOpenChild(activeDate, FoodChild.ENERGY)
            ExplicitFoodDestination.Plan -> onOpenChild(activeDate, FoodChild.PLAN)
            ExplicitFoodDestination.Quality -> subpage = FoodSubpage.Quality
            ExplicitFoodDestination.Settings -> subpage = FoodSubpage.Settings
            ExplicitFoodDestination.QuickNote -> subpage = FoodSubpage.QuickNote
            ExplicitFoodDestination.CaptureMain,
            ExplicitFoodDestination.CaptureBarcode,
            ExplicitFoodDestination.CapturePhoto,
            ExplicitFoodDestination.CaptureVoice -> onOpenCapture(activeDate, resolveCaptureMode(dest), null)
        }
    }

    when (subpage) {
        FoodSubpage.Week -> {
            FoodWeekSubpageHost(
                interceptBack = allowLocalBack,
                activeDate = activeDate,
                zone = zone,
                hasDock = true,
                onOpenChild = onOpenChild,
                onSelectDay = { picked ->
                    stepTo(picked)
                    subpage = FoodSubpage.None
                },
                onBack = { subpage = FoodSubpage.None },
            )
            return
        }
        FoodSubpage.Quality -> {
            DietQualitySubpageHost(
                activeDate = activeDate,
                zone = zone,
                onBack = { subpage = FoodSubpage.None },
            )
            return
        }
        FoodSubpage.Settings -> {
            FoodSettingsSubpageHost(
                activeDate = activeDate,
                zone = zone,
                onOpenPlan = {
                    subpage = FoodSubpage.None
                    onOpenChild(activeDate, FoodChild.PLAN)
                },
                onBack = { subpage = FoodSubpage.None },
            )
            return
        }
        FoodSubpage.QuickNote -> {
            QuickNoteModalHost(
                selectedDate = activeDate,
                origin = RouteOrigin.journal,
                repo = viewModel.repo,
                onOpenFoodCapture = { mode ->
                    subpage = FoodSubpage.None
                    onOpenCapture(activeDate, mode, null)
                },
                onDataMutated = {
                    CoreReaderState.noteDataChanged()
                    viewModel.gooseSnapshots.noteLocalMutation()
                    refreshTick++
                },
                onDismiss = { subpage = FoodSubpage.None },
            )
            return
        }
        FoodSubpage.MealDetail -> {
            val mealId = selectedMealId
            if (mealId != null) {
                MealDetailSubpageHost(
                    mealId = mealId,
                    activeDate = activeDate,
                    zone = zone,
                    onEdit = { subpage = FoodSubpage.MealEdit },
                    onMutated = {
                        CoreReaderState.noteDataChanged()
                        viewModel.gooseSnapshots.noteLocalMutation()
                        refreshTick++
                    },
                    onNotice = { notices?.show(it) },
                    onBack = { subpage = FoodSubpage.None },
                )
                return
            }
        }
        FoodSubpage.MealEdit -> {
            val mealId = selectedMealId
            if (mealId != null) {
                MealEditSubpageHost(
                    mealId = mealId,
                    activeDate = activeDate,
                    zone = zone,
                    onSaved = {
                        CoreReaderState.noteDataChanged()
                        viewModel.gooseSnapshots.noteLocalMutation()
                        refreshTick++
                        subpage = FoodSubpage.None
                    },
                    onBack = { subpage = FoodSubpage.MealDetail },
                )
                return
            }
        }
        FoodSubpage.Energy -> {
            onOpenChild(activeDate, FoodChild.ENERGY)
            subpage = FoodSubpage.None
        }
        FoodSubpage.Plan -> {
            onOpenChild(activeDate, FoodChild.PLAN)
            subpage = FoodSubpage.None
        }
        FoodSubpage.None -> Unit
    }

    val handleIntent: (FoodDayIntent) -> Unit = { intent ->
        val explicitDest = classifyFoodDestination(intent.entityId) ?: classifyFoodDestination(intent.draftId)
        when (intent.action) {
            PageAction.selectDay -> intent.dayISO?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.let(::stepTo)
            PageAction.selectWindow -> {
                if (explicitDest != null) dispatchDestination(explicitDest)
            }
            PageAction.openQuickNote -> subpage = FoodSubpage.QuickNote
            PageAction.start -> {
                if (explicitDest != null) {
                    dispatchDestination(explicitDest)
                } else {
                    onOpenCapture(activeDate, FoodCaptureEntryMode.Main, null)
                }
            }
            PageAction.openMealDetail, PageAction.selectItem -> {
                if (explicitDest != null) {
                    dispatchDestination(explicitDest)
                } else if (!intent.entityId.isNullOrBlank()) {
                    selectedMealId = intent.entityId
                    subpage = FoodSubpage.MealDetail
                }
            }
            PageAction.edit -> {
                if (explicitDest != null) {
                    dispatchDestination(explicitDest)
                } else if (!intent.entityId.isNullOrBlank()) {
                    selectedMealId = intent.entityId
                    subpage = FoodSubpage.MealEdit
                } else {
                    onOpenCapture(activeDate, FoodCaptureEntryMode.Main, null)
                }
            }
            PageAction.confirm, PageAction.undo, PageAction.delete -> {
                if (explicitDest != null && intent.action != PageAction.undo) {
                    dispatchDestination(explicitDest)
                } else {
                    val displayed = state
                    scope.launch {
                        if (applyFoodDayChange(context, displayed, intent)) {
                            CoreReaderState.noteDataChanged()
                            viewModel.gooseSnapshots.noteLocalMutation()
                        } else {
                            notices?.show("Food change could not be confirmed. Check the journal.")
                        }
                        refreshTick++
                    }
                }
            }
            PageAction.retry -> refreshTick++
            else -> Unit
        }
    }

    LaunchedEffect(activeDate, state) {
        FoodHostDispatcher.onFoodDay = handleIntent
    }

    val header = GooseHeader(
        title = "Journal",
        trailing = strapNow?.let { GooseHeaderTrailing.Strap(it.state, it.open) }
            ?: GooseHeaderTrailing.Action(GooseAction(label = "Strap", run = onOpenStrapHub)),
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

    GooseJournalPage(
        header = header,
        tabs = { tabs?.invoke() },
        listState = listState,
        logged = listOf(
            GooseSection(title = null) {
                FoodDayPage(state = state, send = handleIntent)
            },
        ),
        related = listOf(
            GooseSection(title = "Explore") {
                GooseListRow("Week", GooseRowKind.Link(), Modifier.testTag("journal.food.week")) {
                    subpage = FoodSubpage.Week
                }
                GooseListRow("Energy", GooseRowKind.Link(), Modifier.testTag("journal.food.energy")) {
                    onOpenChild(activeDate, FoodChild.ENERGY)
                }
                GooseListRow("Diet plan", GooseRowKind.Link(), Modifier.testTag("journal.food.plan")) {
                    onOpenChild(activeDate, FoodChild.PLAN)
                }
                GooseListRow("Diet quality", GooseRowKind.Link(), Modifier.testTag("journal.food.quality")) {
                    subpage = FoodSubpage.Quality
                }
                GooseListRow("Quick note", GooseRowKind.Link(), Modifier.testTag("journal.food.quickNote")) {
                    subpage = FoodSubpage.QuickNote
                }
                GooseListRow("Food settings", GooseRowKind.Link(), Modifier.testTag("journal.food.settings")) {
                    subpage = FoodSubpage.Settings
                }
            },
        ),
    )
}

// ---- Pushed FoodEnergy Route Host (DC-P3FBW-018) ----

@Composable
internal fun FoodRouteHost(
    allowLocalBack: Boolean,
    route: GooseRoute.FoodEnergy,
    fallbackDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onSelectDate: (LocalDate) -> Unit,
    onOpenCapture: (LocalDate, FoodCaptureEntryMode, FoodCaptureLaunch?) -> Unit,
    onOpenChild: (LocalDate, FoodChild) -> Unit,
    onOpenProfile: () -> Unit,
) {
    val resolvedDate = remember(route.day.iso, fallbackDate) {
        route.day.iso.takeIf { it.isNotBlank() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: fallbackDate
    }
    val clock = GooseSessionClocks.current().capture()
    val zone = clock.zone

    when (route.child) {
        FoodChild.LOG -> {
            val listState = rememberLazyListState()
            val context = LocalContext.current
            val notices = LocalGooseNotices.current
            val scope = rememberCoroutineScope()
            val journalRev = rememberJournalRevision()
            var subpage by rememberSaveable(resolvedDate) { mutableStateOf(FoodSubpage.None) }
            var selectedMealId by rememberSaveable(resolvedDate) { mutableStateOf<String?>(null) }
            var refreshTick by remember { mutableIntStateOf(0) }
            var state by remember(resolvedDate, zone.id) {
                mutableStateOf(emptyFoodDayState(resolvedDate.toString(), zone.id, 0L, 0L, missing = listOf("loading")))
            }
            LaunchedEffect(resolvedDate, zone.id, journalRev, refreshTick) {
                val dayIso = resolvedDate.toString()
                val (_, generation) = ensureFoodAdapterHostBound(context)
                val loaded = loadLiveFoodDayState(context, dayIso, zone, clock.epochSec)
                if (loaded != null) {
                    state = loaded
                } else if (state.dayISO != dayIso || "loading" in state.missingReasons) {
                    state = emptyFoodDayState(
                        dayIso = dayIso,
                        zoneId = zone.id,
                        generation = generation,
                        rev = FoodAdapter.currentRevision(),
                        missing = if (CoreReaderState.coreAvailable) listOf("failed") else emptyList(),
                    )
                }
            }

            when (subpage) {
                FoodSubpage.Week -> {
                    FoodWeekSubpageHost(
                        interceptBack = allowLocalBack,
                        activeDate = resolvedDate,
                        zone = zone,
                        hasDock = false,
                        onOpenChild = onOpenChild,
                        onSelectDay = { picked ->
                            onSelectDate(picked)
                            subpage = FoodSubpage.None
                        },
                        onBack = { subpage = FoodSubpage.None },
                    )
                    return
                }
                FoodSubpage.Quality -> {
                    DietQualitySubpageHost(
                        activeDate = resolvedDate,
                        zone = zone,
                        onBack = { subpage = FoodSubpage.None },
                    )
                    return
                }
                FoodSubpage.Settings -> {
                    FoodSettingsSubpageHost(
                        activeDate = resolvedDate,
                        zone = zone,
                        onOpenPlan = {
                            subpage = FoodSubpage.None
                            onOpenChild(resolvedDate, FoodChild.PLAN)
                        },
                        onBack = { subpage = FoodSubpage.None },
                    )
                    return
                }
                FoodSubpage.QuickNote -> {
                    QuickNoteModalHost(
                        selectedDate = resolvedDate,
                        origin = RouteOrigin.journal,
                        repo = viewModel.repo,
                        onOpenFoodCapture = { mode ->
                            subpage = FoodSubpage.None
                            onOpenCapture(resolvedDate, mode, null)
                        },
                        onDataMutated = {
                            CoreReaderState.noteDataChanged()
                            viewModel.gooseSnapshots.noteLocalMutation()
                            refreshTick++
                        },
                        onDismiss = { subpage = FoodSubpage.None },
                    )
                    return
                }
                FoodSubpage.MealDetail -> {
                    val mealId = selectedMealId
                    if (mealId != null) {
                        MealDetailSubpageHost(
                            mealId = mealId,
                            activeDate = resolvedDate,
                            zone = zone,
                            onEdit = { subpage = FoodSubpage.MealEdit },
                            onMutated = {
                                CoreReaderState.noteDataChanged()
                                viewModel.gooseSnapshots.noteLocalMutation()
                                refreshTick++
                            },
                            onNotice = {},
                            onBack = { subpage = FoodSubpage.None },
                        )
                        return
                    }
                }
                FoodSubpage.MealEdit -> {
                    val mealId = selectedMealId
                    if (mealId != null) {
                        MealEditSubpageHost(
                            mealId = mealId,
                            activeDate = resolvedDate,
                            zone = zone,
                            onSaved = {
                                CoreReaderState.noteDataChanged()
                                viewModel.gooseSnapshots.noteLocalMutation()
                                refreshTick++
                                subpage = FoodSubpage.None
                            },
                            onBack = { subpage = FoodSubpage.MealDetail },
                        )
                        return
                    }
                }
                else -> Unit
            }

            fun dispatchRouteDest(dest: ExplicitFoodDestination) {
                when (dest) {
                    ExplicitFoodDestination.Day -> subpage = FoodSubpage.None
                    ExplicitFoodDestination.Week -> subpage = FoodSubpage.Week
                    ExplicitFoodDestination.Energy -> onOpenChild(resolvedDate, FoodChild.ENERGY)
                    ExplicitFoodDestination.Plan -> onOpenChild(resolvedDate, FoodChild.PLAN)
                    ExplicitFoodDestination.Quality -> subpage = FoodSubpage.Quality
                    ExplicitFoodDestination.Settings -> subpage = FoodSubpage.Settings
                    ExplicitFoodDestination.QuickNote -> subpage = FoodSubpage.QuickNote
                    ExplicitFoodDestination.CaptureMain,
                    ExplicitFoodDestination.CaptureBarcode,
                    ExplicitFoodDestination.CapturePhoto,
                    ExplicitFoodDestination.CaptureVoice -> onOpenCapture(resolvedDate, resolveCaptureMode(dest), null)
                }
            }

            GooseDetailPage(
                header = GooseHeader(title = "Food", back = GooseAction(label = "Back", run = onBack)),
                listState = listState,
                figure = {
                    FoodDayPage(state = state) { intent ->
                        val explicitDest = classifyFoodDestination(intent.entityId) ?: classifyFoodDestination(intent.draftId)
                        when (intent.action) {
                            PageAction.selectDay -> intent.dayISO?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.let(onSelectDate)
                            PageAction.selectWindow -> if (explicitDest != null) dispatchRouteDest(explicitDest)
                            PageAction.openQuickNote -> subpage = FoodSubpage.QuickNote
                            PageAction.start -> if (explicitDest != null) dispatchRouteDest(explicitDest) else onOpenCapture(resolvedDate, FoodCaptureEntryMode.Main, null)
                            PageAction.openMealDetail, PageAction.selectItem -> {
                                if (explicitDest != null) {
                                    dispatchRouteDest(explicitDest)
                                } else if (!intent.entityId.isNullOrBlank()) {
                                    selectedMealId = intent.entityId
                                    subpage = FoodSubpage.MealDetail
                                }
                            }
                            PageAction.edit -> {
                                if (explicitDest != null) {
                                    dispatchRouteDest(explicitDest)
                                } else if (!intent.entityId.isNullOrBlank()) {
                                    selectedMealId = intent.entityId
                                    subpage = FoodSubpage.MealEdit
                                } else {
                                    onOpenCapture(resolvedDate, FoodCaptureEntryMode.Main, null)
                                }
                            }
                            PageAction.confirm, PageAction.undo, PageAction.delete -> {
                                if (explicitDest != null && intent.action != PageAction.undo) {
                                    dispatchRouteDest(explicitDest)
                                } else {
                                    val displayed = state
                                    scope.launch {
                                        if (applyFoodDayChange(context, displayed, intent)) {
                                            CoreReaderState.noteDataChanged()
                                            viewModel.gooseSnapshots.noteLocalMutation()
                                        } else {
                                            notices?.show("Food change could not be confirmed. Check the journal.")
                                        }
                                        refreshTick++
                                    }
                                }
                            }
                            PageAction.retry -> refreshTick++
                            PageAction.back, PageAction.dismiss -> onBack()
                            else -> Unit
                        }
                    }
                },
                related = listOf(
                    GooseSection("Explore") {
                        GooseListRow("Energy", GooseRowKind.Link()) { onOpenChild(resolvedDate, FoodChild.ENERGY) }
                        GooseListRow("Diet plan", GooseRowKind.Link()) { onOpenChild(resolvedDate, FoodChild.PLAN) }
                    },
                ),
            )
        }
        FoodChild.WEEK -> FoodWeekSubpageHost(
            activeDate = resolvedDate,
            zone = zone,
            hasDock = false,
            onOpenChild = onOpenChild,
            onSelectDay = onSelectDate,
            onBack = onBack,
        )
        FoodChild.QUALITY -> DietQualitySubpageHost(resolvedDate, zone, onBack)
        FoodChild.ENERGY -> FoodEnergySubpageHost(
            activeDate = resolvedDate,
            zone = zone,
            onSelectDate = onSelectDate,
            onOpenChild = onOpenChild,
            onOpenProfile = onOpenProfile,
            onBack = onBack,
        )
        FoodChild.PLAN -> DietPlanSubpageHost(
            activeDate = resolvedDate,
            zone = zone,
            viewModel = viewModel,
            allowLocalBack = allowLocalBack,
            onBack = onBack,
        )
    }
}

/** Week navigation stays local to the parent entry. Only choosing a day changes the food log. */
internal data class FoodWeekSelection(val day: LocalDate, val calendarWeek: Boolean = false) {
    companion object {
        val Saver = listSaver<FoodWeekSelection, Any>(
            save = { listOf(it.day.toEpochDay(), it.calendarWeek) },
            restore = { FoodWeekSelection(LocalDate.ofEpochDay(it[0] as Long), it[1] as Boolean) },
        )
    }

    fun handle(
        intent: FoodWeekIntent,
        today: LocalDate,
        onSelectDay: (LocalDate) -> Unit,
        onOpenChild: (LocalDate, FoodChild) -> Unit,
        onBack: () -> Unit,
        onRetry: () -> Unit,
    ): FoodWeekSelection {
        when (intent.action) {
            PageAction.selectWindow -> when (intent.entityId) {
                "calendar_week" -> return copy(calendarWeek = true)
                "rolling_7d" -> return copy(calendarWeek = false)
                else -> return this
            }
            PageAction.selectDay -> {
                val iso = intent.dayISO ?: intent.entityId ?: return this
                val target = runCatching { LocalDate.parse(iso) }.getOrNull() ?: return this
                if (intent.entityId == "prev_week" || intent.entityId == "next_week") {
                    return copy(day = minOf(target, today))
                }
                if (target <= today) onSelectDay(target)
            }
            PageAction.selectItem -> {
                val child = relatedFoodChild(intent.entityId) ?: return this
                val selected = intent.dayISO?.let { runCatching { LocalDate.parse(it) }.getOrNull() ?: return this }
                    ?: day
                onOpenChild(minOf(selected, today), child)
            }
            PageAction.retry -> onRetry()
            PageAction.back, PageAction.dismiss -> onBack()
            else -> Unit
        }
        return this
    }
}

internal fun relatedFoodChild(entityId: String?): FoodChild? = when (classifyFoodDestination(entityId)) {
    ExplicitFoodDestination.Energy -> FoodChild.ENERGY
    ExplicitFoodDestination.Plan -> FoodChild.PLAN
    ExplicitFoodDestination.Quality -> FoodChild.QUALITY
    ExplicitFoodDestination.Week -> FoodChild.WEEK
    else -> null
}

@Composable
internal fun FoodWeekSubpageHost(
    activeDate: LocalDate,
    zone: ZoneId,
    hasDock: Boolean,
    onOpenChild: (LocalDate, FoodChild) -> Unit,
    onSelectDay: (LocalDate) -> Unit,
    onBack: () -> Unit,
    sessionClock: GooseSessionClock = GooseSessionClocks.current(),
    interceptBack: Boolean = false,
) {
    val context = LocalContext.current
    val journalRev = rememberJournalRevision()
    val clock = sessionClock.capture(zone)
    var selection by rememberSaveable(activeDate, stateSaver = FoodWeekSelection.Saver) {
        mutableStateOf(FoodWeekSelection(activeDate))
    }
    val weekDay = minOf(selection.day, clock.logicalDay)
    val calendarWeek = selection.calendarWeek
    var refreshTick by remember { mutableIntStateOf(0) }
    var state by remember(weekDay, calendarWeek, zone.id) {
        mutableStateOf(
            FoodWeekState(
                generation = 0L,
                sourceRevision = 0L,
                dayISO = weekDay.toString(),
                zoneID = zone.id,
                source = null,
                missingReasons = listOf("loading"),
                days = emptyList(),
                kcal = emptyList(),
                measuredDays = 0,
                meanKcal = null,
                burnKcal = emptyList(),
                targetsKcal = emptyList(),
                complete = emptyList(),
            ),
        )
    }
    LaunchedEffect(weekDay, calendarWeek, zone.id, journalRev, refreshTick) {
        val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
        val req = FoodWeekRequest(
            generation = generation,
            sessionId = sessionKey,
            sourceRevision = FoodAdapter.currentRevision(),
            nowSec = clock.epochSec,
            dayISO = weekDay.toString(),
            zoneID = zone.id,
            calendarWeek = calendarWeek,
        )
        val loaded = withContext(Dispatchers.IO) {
            try {
                if (isSampleFoodSessionKey(sessionKey) && !inSample()) return@withContext null
                withFoodEnergyProfile(context) { profile ->
                    (FoodAdapter.foodWeek(req, profile) as? Result.Ok)?.value
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
        }
        state = loaded?.let(::presentFoodWeek)?.copy(calendarWeek = calendarWeek)
            ?: state.copy(missingReasons = listOf("failed"))
    }
    val handle: (FoodWeekIntent) -> Unit = { intent ->
        selection = selection.handle(
            intent, sessionClock.capture(zone).logicalDay,
            onSelectDay, onOpenChild, onBack, onRetry = { refreshTick++ },
        )
    }
    val active = LocalGooseDoorIsActive.current
    // Only embedded Week sits outside the router stack. Pushed Week (from Energy),
    // overlays and outgoing pages leave Back with the active child or shell.
    BackHandler(enabled = active && interceptBack, onBack = onBack)
    DisposableEffect(active, handle) {
        if (active) FoodHostDispatcher.onFoodWeek = handle
        onDispose { if (FoodHostDispatcher.onFoodWeek === handle) FoodHostDispatcher.onFoodWeek = null }
    }
    GooseAnalysisPage(
        hasDock = hasDock,
        header = GooseHeader(title = "Food week", back = GooseAction(label = "Back", run = onBack)),
        plots = { FoodWeekPage(state = state, send = handle) },
    )
}

/** In-process previews can use the fixture's entries but never the live profile or burn store. */
private fun previewEnergyHistory(
    fixture: JournalSampleSource,
    end: LocalDate,
    clock: ReadContext,
    request: FoodEnergyRequest,
    window: FoodEnergyWindow,
): FoodWeekState {
    val dates = List(window.days) { end.minusDays(window.days - 1L - it) }
    val intake = dates.map { date ->
        val day = fixture.foodDay(date.toString()) ?: return@map null
        val entries = day.meals.flatMap { it.entries }.filter { it.loggedAt in 1L..clock.epochSec }
        if (entries.isEmpty()) return@map null
        entries.sumOf { it.totals["energy_kcal"]?.takeIf { kcal -> kcal.isFinite() && kcal >= 0 } ?: return@map null }
    }
    val values = intake.filterNotNull()
    val open = clock.logicalDay.takeIf { it in dates }
    return FoodWeekState(
        generation = request.generation, sourceRevision = request.sourceRevision,
        dayISO = request.dayISO, zoneID = request.zoneID, source = "sample",
        missingReasons = listOf("no_burn_telemetry"), days = dates.map { it.toString() },
        kcal = intake, measuredDays = values.size, meanKcal = values.takeIf { it.isNotEmpty() }?.average(),
        burnKcal = List(dates.size) { null }, targetsKcal = List(dates.size) { null },
        complete = List(dates.size) { false }, openDayISO = open?.toString(), cutoffSec = open?.let { clock.epochSec },
    )
}

@Composable
private fun FoodEnergySubpageHost(
    activeDate: LocalDate,
    zone: ZoneId,
    onSelectDate: (LocalDate) -> Unit,
    onOpenChild: (LocalDate, FoodChild) -> Unit,
    onOpenProfile: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val journalRev = rememberJournalRevision()
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var window by rememberSaveable { mutableStateOf(FoodEnergyWindow.Day) }
    val empty = remember(activeDate, zone.id, window) {
        FoodEnergyState(
            generation = 0L,
            sourceRevision = 0L,
            dayISO = activeDate.toString(),
            zoneID = zone.id,
            source = null,
            missingReasons = emptyList(),
            consumedKcal = null,
            expendedKcal = null,
            balanceKcal = null,
            rate = null,
            measuredKcal = null,
            predictedKcal = null,
            coverage = null,
            assumptions = emptyList(),
            bands = emptyList(),
            window = window,
        )
    }
    var state by remember(empty, journalRev, refreshTick) {
        mutableStateOf(empty.copy(missingReasons = listOf("loading")))
    }
    if (showSettings) {
        FoodSettingsSubpageHost(
            activeDate = activeDate,
            zone = zone,
            onOpenPlan = {
                showSettings = false
                onOpenChild(activeDate, FoodChild.PLAN)
            },
            onBack = { showSettings = false },
        )
        return
    }
    LaunchedEffect(empty, journalRev, refreshTick) {
        val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
        val clock = GooseSessionClocks.current().capture(zone)
        val req = FoodEnergyRequest(
            generation = generation,
            sessionId = sessionKey,
            sourceRevision = FoodAdapter.currentRevision(),
            nowSec = clock.epochSec,
            dayISO = activeDate.toString(),
            zoneID = zone.id,
            profileId = "default",
            comparisonDayISO = null,
        )
        val loaded = withContext(Dispatchers.IO + clock.element()) {
            try {
                // A preview in the live process has no isolated native profile or activity store.
                if (isSampleFoodSessionKey(sessionKey) && (context.applicationContext as? NoopApplication)?.isSampleProcess != true) {
                    val fixture = JournalPresenter.sampleSourceOrNull(context, activeDate, zone)
                    if (empty.window != FoodEnergyWindow.Day) {
                        if (fixture == null) return@withContext null
                        return@withContext empty.copy(
                            generation = generation, sourceRevision = req.sourceRevision, source = "sample",
                            history = previewEnergyHistory(fixture, activeDate, clock, req, empty.window),
                        )
                    }
                    val food = projectSampleFoodDay(fixture?.foodDay(req.dayISO), req.dayISO, zone, generation)
                    return@withContext empty.copy(
                        generation = generation,
                        source = "sample",
                        consumedKcal = food?.energyKcal,
                        traceEpochSec = food?.traceEpochSec.orEmpty(),
                        eatenKcal = food?.eatenKcal.orEmpty(),
                        missingReasons = listOf("no_burn_telemetry"),
                    )
                }
                withFoodEnergyProfile(context) { profile ->
                    if (empty.window != FoodEnergyWindow.Day) {
                        val projection = FoodAdapter.foodEnergyHistory(req, empty.window, profile).getOrNull()
                            ?: return@withFoodEnergyProfile null
                        return@withFoodEnergyProfile empty.copy(
                            generation = projection.generation,
                            sourceRevision = projection.sourceRevision,
                            source = projection.source,
                            missingReasons = projection.missingReasons,
                            hasDietPlan = projection.hasDietPlan,
                            history = presentFoodWeek(projection),
                        )
                    }
                    val timed = req.copy(bedtimeSec = foodBedtimeSec(context, activeDate, zone))
                    (FoodAdapter.foodEnergy(timed, profile) as? Result.Ok)?.value?.let(::presentFoodEnergy)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
        }
        state = loaded?.takeIf {
            it.dayISO == req.dayISO && it.window == empty.window &&
                req.sourceRevision == FoodAdapter.currentRevision() &&
                FoodAdapter.hostGenerationProvider?.invoke() == generation &&
                foodSessionKey(context.applicationContext ?: context) == sessionKey
        } ?: empty.copy(missingReasons = listOf("failed"))
    }
    val handle: (FoodEnergyIntent) -> Unit = { intent ->
        when (intent.action) {
            PageAction.selectWindow -> if (intent.dayISO == state.dayISO && intent.generation == state.generation) {
                FoodEnergyWindow.entries.firstOrNull { it.id == intent.entityId }?.let { window = it }
            }
            PageAction.selectDay -> intent.dayISO?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.let(onSelectDate)
            PageAction.selectItem, PageAction.edit -> when (intent.entityId) {
                "settings", "food_settings" -> showSettings = true
                "profile" -> onOpenProfile()
                else -> relatedFoodChild(intent.entityId)?.let { onOpenChild(activeDate, it) }
            }
            PageAction.retry -> refreshTick++
            PageAction.back, PageAction.dismiss -> onBack()
            else -> Unit
        }
    }
    val active = LocalGooseDoorIsActive.current
    DisposableEffect(active, handle) {
        if (active) FoodHostDispatcher.onFoodEnergy = handle
        onDispose { if (FoodHostDispatcher.onFoodEnergy === handle) FoodHostDispatcher.onFoodEnergy = null }
    }
    GooseAnalysisPage(
        header = GooseHeader(title = "Energy", back = GooseAction(label = "Back", run = onBack)),
        plots = { FoodEnergyPage(state = state, send = handle) },
        related = listOf(
            GooseSection("Plan and quality") {
                GooseListRow("Diet plan", GooseRowKind.Link()) { onOpenChild(activeDate, FoodChild.PLAN) }
                GooseListRow("Diet quality", GooseRowKind.Link()) { onOpenChild(activeDate, FoodChild.QUALITY) }
                GooseListRow("Food settings", GooseRowKind.Link()) { showSettings = true }
                GooseListRow("Profile", GooseRowKind.Link()) { onOpenProfile() }
            },
        ),
    )
}

@Composable
private fun DietPlanSubpageHost(
    activeDate: LocalDate,
    zone: ZoneId,
    viewModel: AppViewModel,
    allowLocalBack: Boolean,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notices = LocalGooseNotices.current
    val journalRev = rememberJournalRevision()
    var refreshTick by remember { mutableIntStateOf(0) }
    var state by remember(activeDate, zone.id) {
        mutableStateOf(
            DietPlanState(
                generation = 0L,
                sourceRevision = 0L,
                dayISO = activeDate.toString(),
                zoneID = zone.id,
                source = null,
                missingReasons = emptyList(),
                revision = 0L,
                targetKcal = null,
                changePending = false,
                advice = emptyList(),
                trainingGoals = emptyList(),
                weighInsKg = emptyList(),
                weeklyChangeKg = null,
            ),
        )
    }
    LaunchedEffect(activeDate, zone.id, journalRev, refreshTick) {
        val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
        val req = DietPlanRequest(
            generation = generation,
            sessionId = sessionKey,
            sourceRevision = FoodAdapter.currentRevision(),
            nowSec = GooseSessionClocks.current().capture(zone).epochSec,
            dayISO = activeDate.toString(),
            zoneID = zone.id,
            personId = "default",
            planRevision = state.revision,
            burnBasis = "measured",
            trainingDays = emptyList(),
        )
        val loaded = withContext(Dispatchers.IO) {
            try {
                (FoodAdapter.dietPlan(req) as? Result.Ok)?.value
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
        }
        if (loaded != null) state = presentDietPlan(loaded)
    }
    suspend fun saveChange(intent: DietPlanIntent, inlineWeighIn: Boolean = false): Boolean {
        val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
        val resolvedDraft = when {
            intent.action == PageAction.delete -> intent.draftId ?: "__END_PLAN__"
            else -> intent.draftId.orEmpty()
        }
        if (resolvedDraft.isBlank() || intent.generation != generation || isSampleFoodSessionKey(sessionKey) ||
            (inlineWeighIn && intent.dayISO != activeDate.toString())
        ) {
            if (!inlineWeighIn) notices?.show("Diet plan update could not be saved.")
            return false
        }
        val cmd = PlanChange(
            sessionId = sessionKey,
            generation = generation,
            dayISO = activeDate.toString(),
            zoneID = zone.id,
            operationId = intent.operationId ?: "plan-${UUID.randomUUID()}",
            expectedRevision = state.sourceRevision,
            draftId = resolvedDraft,
            burnRevision = state.sourceRevision,
        )
        val saved = withContext(Dispatchers.IO) {
            try {
                FoodAdapter.saveDietPlan(cmd)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
        }
        val receipt = (saved as? Result.Ok)?.value
        if (receipt == null || (inlineWeighIn && (receipt.generation != generation || receipt.operationId != cmd.operationId))) {
            if (!inlineWeighIn) notices?.show("Diet plan could not be saved.")
            return false
        }
        CoreReaderState.noteDataChanged()
        viewModel.gooseSnapshots.noteLocalMutation()
        refreshTick++
        return true
    }
    val handle: (DietPlanIntent) -> Unit = { intent ->
        when (intent.action) {
            PageAction.save, PageAction.confirm, PageAction.delete -> {
                scope.launch { saveChange(intent) }
            }
            PageAction.retry -> refreshTick++
            PageAction.back, PageAction.dismiss -> onBack()
            else -> Unit
        }
    }
    LaunchedEffect(state) { FoodHostDispatcher.onDietPlan = handle }
    DietPlanDetailContent(state, allowLocalBack, onBack, handle) { intent ->
        saveChange(intent, inlineWeighIn = intent.entityId == "weigh_in")
    }
}

@Composable
internal fun DietPlanDetailContent(
    state: DietPlanState,
    allowLocalBack: Boolean,
    onBack: () -> Unit,
    send: (DietPlanIntent) -> Unit,
    saveSetup: suspend (DietPlanIntent) -> Boolean,
) {
    var editorBack by remember { mutableStateOf<(() -> Unit)?>(null) }
    GooseDetailPage(
        header = GooseHeader(title = "Diet plan", back = GooseAction(label = "Back", run = editorBack ?: onBack)),
        figure = {
            DietPlanPage(
                state = state,
                send = send,
                saveSetup = saveSetup,
                editorEffect = { requestClose ->
                    // Keep the same registry entry through confirmation and the save receipt.
                    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
                    BackHandler(enabled = allowLocalBack, onBack = requestClose)
                    val close by rememberUpdatedState(requestClose)
                    DisposableEffect(Unit) {
                        editorBack = { close() }
                        onDispose { editorBack = null }
                    }
                },
            )
        },
    )
}

@Composable
private fun DietQualitySubpageHost(
    activeDate: LocalDate,
    zone: ZoneId,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val journalRev = rememberJournalRevision()
    var refreshTick by remember { mutableIntStateOf(0) }
    var nutrientDays by rememberSaveable(activeDate, zone.id) { mutableIntStateOf(7) }
    var state by remember(activeDate, zone.id, nutrientDays) {
        mutableStateOf(
            DietQualityState(
                generation = 0L,
                sourceRevision = 0L,
                dayISO = activeDate.toString(),
                zoneID = zone.id,
                source = null,
                missingReasons = listOf("loading"),
                daysMeasured = 0,
                ahei = null,
                parts = emptyList(),
                processedShare = null,
                nutrients = emptyList(),
                nutrientLoggedDays = 0,
                weekNeeded = 0,
                today = false,
            ),
        )
    }
    LaunchedEffect(activeDate, zone.id, journalRev, refreshTick, nutrientDays) {
        val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
        val req = DietQualityRequest(
            generation = generation,
            sessionId = sessionKey,
            sourceRevision = FoodAdapter.currentRevision(),
            nowSec = GooseSessionClocks.current().capture(zone).epochSec,
            dayISO = activeDate.toString(),
            zoneID = zone.id,
            sexCode = null,
            scoreKey = "ahei2010",
            nutrientDays = nutrientDays,
        )
        val loaded = withContext(Dispatchers.IO) {
            try {
                if (isSampleFoodSessionKey(sessionKey) && !inSample()) return@withContext null
                (FoodAdapter.dietQuality(req) as? Result.Ok)?.value
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
        }
        state = loaded?.let(::presentDietQuality) ?: state.copy(missingReasons = listOf("failed"))
    }
    val handle: (DietQualityIntent) -> Unit = { intent ->
        when (intent.action) {
            PageAction.selectWindow -> when (intent.entityId) {
                "day" -> nutrientDays = 1
                "week" -> nutrientDays = 7
                else -> Unit
            }
            PageAction.retry -> refreshTick++
            PageAction.back, PageAction.dismiss -> onBack()
            else -> Unit
        }
    }
    LaunchedEffect(state) { FoodHostDispatcher.onDietQuality = handle }
    GooseDetailPage(
        header = GooseHeader(title = "Diet quality", back = GooseAction(label = "Back", run = onBack)),
        figure = { DietQualityPage(state = state, nutrientDays = nutrientDays, send = handle) },
    )
}

@Composable
private fun FoodSettingsSubpageHost(
    activeDate: LocalDate,
    zone: ZoneId,
    onOpenPlan: () -> Unit = {},
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notices = LocalGooseNotices.current
    var refreshTick by remember { mutableIntStateOf(0) }
    var state by remember(activeDate, zone.id) {
        mutableStateOf(
            FoodSettingsState(
                generation = 0L,
                sourceRevision = 0L,
                dayISO = activeDate.toString(),
                zoneID = zone.id,
                source = null,
                missingReasons = emptyList(),
                consent = false,
                metric = true,
                revision = 0L,
                packCounts = emptyList(),
                countries = emptyList(),
                pinnedNutrients = emptyList(),
                online = false,
                estimates = false,
                writeBack = FoodDataPrefs(context).writeHealth,
            ),
        )
    }
    LaunchedEffect(activeDate, zone.id, refreshTick) {
        val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
        val req = FoodSettingsRequest(
            generation = generation,
            sessionId = sessionKey,
            sourceRevision = FoodAdapter.currentRevision(),
            nowSec = GooseSessionClocks.current().capture(zone).epochSec,
            dayISO = activeDate.toString(),
            zoneID = zone.id,
            localeId = Locale.getDefault().toLanguageTag(),
            capabilities = listOf("health_connect_write"),
            granted = listOf(FoodDataPrefs(context).writeHealth),
        )
        val loaded = withContext(Dispatchers.IO) {
            try {
                (FoodAdapter.foodSettings(req) as? Result.Ok)?.value
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
        }
        if (loaded != null) state = presentFoodSettings(loaded)
    }
    val handle: (FoodSettingsIntent) -> Unit = { intent ->
        when (intent.action) {
            PageAction.selectItem -> {
                if (intent.entityId == "diet_plan" || intent.entityId == "plan") onOpenPlan()
            }
            PageAction.save, PageAction.confirm, PageAction.revoke, PageAction.requestPermission, PageAction.edit -> {
                scope.launch {
                    val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
                    val rawDraft = when {
                        intent.action == PageAction.revoke && intent.entityId == "consent" -> "consent=false"
                        intent.action == PageAction.confirm && intent.entityId == "consent" ->
                            intent.draftId?.takeIf { it.isNotBlank() } ?: "consent=true"
                        !intent.draftId.isNullOrBlank() -> intent.draftId!!
                        !intent.entityId.isNullOrBlank() -> intent.entityId!!
                        else -> ""
                    }
                    if (rawDraft.isBlank()) {
                        notices?.show("Setting could not be saved.")
                        return@launch
                    }
                    // Both writeBack=true and writeBack:true use the same revision-checked durable writer.
                    val cmd = FoodSettingChange(
                        sessionId = sessionKey,
                        generation = generation,
                        dayISO = activeDate.toString(),
                        zoneID = zone.id,
                        operationId = intent.operationId ?: "setting-${UUID.randomUUID()}",
                        expectedRevision = state.sourceRevision,
                        draftId = rawDraft,
                    )
                    val res = withContext(Dispatchers.IO) {
                        try {
                            FoodAdapter.applyFoodSetting(cmd)
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Throwable) {
                            null
                        }
                    }
                    if (res is Result.Ok) {
                        CoreReaderState.noteDataChanged()
                        refreshTick++
                    } else {
                        notices?.show("Food setting could not be saved.")
                    }
                }
            }
            PageAction.retry -> refreshTick++
            PageAction.back, PageAction.dismiss -> onBack()
            else -> Unit
        }
    }
    LaunchedEffect(state) { FoodHostDispatcher.onFoodSettings = handle }
    GooseSettingsPage(
        header = GooseHeader(title = "Food settings", back = GooseAction(label = "Back", run = onBack)),
        sections = listOf(
            GooseSection(title = null) {
                FoodSettingsPage(state = state, send = handle)
            },
        ),
    )
}

@Composable
private fun MealDetailSubpageHost(
    mealId: String,
    activeDate: LocalDate,
    zone: ZoneId,
    onEdit: () -> Unit,
    onMutated: () -> Unit,
    onNotice: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val journalRev = rememberJournalRevision()
    var refreshTick by remember { mutableIntStateOf(0) }
    var state by remember(mealId, activeDate) {
        mutableStateOf(
            MealDetailState(
                generation = 0L,
                sourceRevision = 0L,
                dayISO = activeDate.toString(),
                zoneID = zone.id,
                source = null,
                missingReasons = emptyList(),
                mealId = mealId,
                title = "Meal",
                kcal = null,
                proteinG = null,
                entryIds = emptyList(),
                historyIds = emptyList(),
                channels = emptyList(),
                capabilities = listOf("edit", "delete", "recipe", "repeat"),
            ),
        )
    }
    LaunchedEffect(mealId, activeDate, zone.id, journalRev, refreshTick) {
        val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
        val req = MealDetailRequest(
            generation = generation,
            sessionId = sessionKey,
            sourceRevision = FoodAdapter.currentRevision(),
            nowSec = GooseSessionClocks.current().capture(zone).epochSec,
            dayISO = activeDate.toString(),
            zoneID = zone.id,
            mealId = mealId,
            itemId = null,
        )
        val loaded = withContext(Dispatchers.IO) {
            try {
                (FoodAdapter.mealDetail(req) as? Result.Ok)?.value
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
        }
        if (loaded != null) state = presentMealDetail(loaded)
    }
    val handle: (MealDetailIntent) -> Unit = { intent ->
        when (intent.action) {
            PageAction.edit -> onEdit()
            PageAction.delete -> scope.launch {
                val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
                val req = MealActionRequest(
                    sessionId = sessionKey,
                    generation = generation,
                    dayISO = activeDate.toString(),
                    zoneID = zone.id,
                    operationId = intent.operationId ?: "rm-${UUID.randomUUID()}",
                    expectedRevision = state.sourceRevision,
                    mealId = state.mealId.ifBlank { mealId },
                    action = MealAction.remove,
                    targetDayISO = null,
                )
                val res = withContext(Dispatchers.IO) {
                    try {
                        FoodAdapter.applyMealAction(req)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                        null
                    }
                }
                if (res is Result.Ok) {
                    onMutated()
                    onBack()
                } else {
                    onNotice("Meal could not be removed.")
                }
            }
            PageAction.save -> scope.launch {
                val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
                val req = MealActionRequest(
                    sessionId = sessionKey,
                    generation = generation,
                    dayISO = activeDate.toString(),
                    zoneID = zone.id,
                    operationId = intent.operationId ?: "recipe-${UUID.randomUUID()}",
                    expectedRevision = state.sourceRevision,
                    mealId = state.mealId.ifBlank { mealId },
                    action = MealAction.recipe,
                    targetDayISO = null,
                )
                val res = withContext(Dispatchers.IO) {
                    try {
                        FoodAdapter.applyMealAction(req)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                        null
                    }
                }
                if (res is Result.Ok) {
                    onNotice("Saved recipe")
                } else {
                    onNotice("Recipe could not be saved.")
                }
            }
            PageAction.confirm -> scope.launch {
                val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
                val req = MealActionRequest(
                    sessionId = sessionKey,
                    generation = generation,
                    dayISO = activeDate.toString(),
                    zoneID = zone.id,
                    operationId = intent.operationId ?: "repeat-${UUID.randomUUID()}",
                    expectedRevision = state.sourceRevision,
                    mealId = state.mealId.ifBlank { mealId },
                    action = MealAction.repeatMeal,
                    targetDayISO = intent.dayISO ?: GooseSessionClocks.current().capture().logicalDay.toString(),
                )
                val res = withContext(Dispatchers.IO) {
                    try {
                        FoodAdapter.applyMealAction(req)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                        null
                    }
                }
                if (res is Result.Ok) {
                    onMutated()
                } else {
                    onNotice("Meal could not be repeated.")
                }
            }
            PageAction.retry -> refreshTick++
            PageAction.back, PageAction.dismiss -> onBack()
            else -> Unit
        }
    }
    LaunchedEffect(state) { FoodHostDispatcher.onMealDetail = handle }
    GooseDetailPage(
        header = GooseHeader(title = state.title, back = GooseAction(label = "Back", run = onBack)),
        figure = { MealDetailPage(state = state, send = handle) },
    )
}

@Composable
private fun MealEditSubpageHost(
    mealId: String,
    activeDate: LocalDate,
    zone: ZoneId,
    onSaved: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember(mealId, activeDate) {
        mutableStateOf(
            MealEditState(
                generation = 0L,
                sourceRevision = 0L,
                dayISO = activeDate.toString(),
                zoneID = zone.id,
                source = null,
                missingReasons = emptyList(),
                mealId = mealId,
                revision = 0L,
                title = "Meal",
                kcal = null,
                fieldErrors = emptyList(),
            ),
        )
    }
    LaunchedEffect(mealId, activeDate, zone.id) {
        val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
        val req = MealEditRequest(
            generation = generation,
            sessionId = sessionKey,
            sourceRevision = FoodAdapter.currentRevision(),
            nowSec = GooseSessionClocks.current().capture(zone).epochSec,
            dayISO = activeDate.toString(),
            zoneID = zone.id,
            mealId = mealId,
            expectedRevision = state.revision,
            grams = null,
            kcal = null,
            proteinG = null,
            fatG = null,
            carbsG = null,
            instantSec = null,
            slotId = null,
        )
        val loaded = withContext(Dispatchers.IO) {
            try {
                (FoodAdapter.mealEdit(req) as? Result.Ok)?.value
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
        }
        if (loaded != null) state = presentMealEdit(loaded)
    }
    val handle: (MealEditIntent) -> Unit = { intent ->
        when (intent.action) {
            PageAction.edit -> if (state.fieldErrors.isNotEmpty()) {
                state = state.copy(fieldErrors = emptyList())
            }
            PageAction.delete -> scope.launch {
                val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
                val targetMeal = intent.entityId?.takeIf { it.isNotBlank() } ?: state.mealId.ifBlank { mealId }
                val req = MealActionRequest(
                    sessionId = sessionKey,
                    generation = generation,
                    dayISO = activeDate.toString(),
                    zoneID = zone.id,
                    operationId = intent.operationId ?: "rm-${UUID.randomUUID()}",
                    expectedRevision = state.sourceRevision,
                    mealId = targetMeal,
                    action = MealAction.remove,
                    targetDayISO = null,
                )
                val res = withContext(Dispatchers.IO) {
                    try {
                        FoodAdapter.applyMealAction(req)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                        null
                    }
                }
                if (res is Result.Ok) {
                    onSaved()
                } else {
                    state = state.copy(fieldErrors = listOf("Could not remove this meal."))
                }
            }
            PageAction.confirm -> scope.launch {
                val rawDraft = intent.draftId.orEmpty()
                if (rawDraft == "duplicate" || rawDraft.startsWith("duplicate:")) {
                    val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
                    val targetMeal = intent.entityId?.takeIf { it.isNotBlank() } ?: state.mealId.ifBlank { mealId }
                    val req = MealActionRequest(
                        sessionId = sessionKey,
                        generation = generation,
                        dayISO = activeDate.toString(),
                        zoneID = zone.id,
                        operationId = intent.operationId ?: "dup-${UUID.randomUUID()}",
                        expectedRevision = state.sourceRevision,
                        mealId = targetMeal,
                        action = MealAction.repeatMeal,
                        targetDayISO = intent.dayISO ?: activeDate.toString(),
                    )
                    val res = withContext(Dispatchers.IO) {
                        try {
                            FoodAdapter.applyMealAction(req)
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Throwable) {
                            null
                        }
                    }
                    if (res is Result.Ok) {
                        onSaved()
                    } else {
                        state = state.copy(fieldErrors = listOf("Could not duplicate this meal."))
                    }
                }
            }
            PageAction.save -> scope.launch {
                val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
                val stagedDraftId = "meal-edit-${UUID.randomUUID()}"
                val staged = try {
                    FoodAdapter.stageMealEditDraft(stagedDraftId, intent.draftId.orEmpty(), state.dayISO, state.zoneID)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    state = state.copy(fieldErrors = listOf("Check the portion, time and meal slot."))
                    return@launch
                }
                if (staged.mealId != state.mealId || state.generation != generation) {
                    state = state.copy(fieldErrors = listOf("Reopen this meal before saving changes."))
                    return@launch
                }
                val cmd = VersionedMealChange(
                    sessionId = sessionKey,
                    generation = generation,
                    dayISO = activeDate.toString(),
                    zoneID = zone.id,
                    operationId = intent.operationId ?: "edit-${UUID.randomUUID()}",
                    expectedRevision = state.sourceRevision,
                    mealId = staged.mealId,
                    draftId = stagedDraftId,
                )
                val res = withContext(Dispatchers.IO) {
                    try {
                        FoodAdapter.editMeal(cmd)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                        null
                    }
                }
                if (res is Result.Ok) {
                    onSaved()
                } else {
                    state = state.copy(fieldErrors = listOf("Meal edits could not be saved."))
                }
            }
            PageAction.cancel, PageAction.back, PageAction.dismiss -> onBack()
            else -> Unit
        }
    }
    LaunchedEffect(state) { FoodHostDispatcher.onMealEdit = handle }
    GooseDetailPage(
        header = GooseHeader(title = "Edit meal", back = GooseAction(label = "Back", run = onBack)),
        figure = { MealEditPage(state = state, send = handle) },
    )
}

// ---- Shared QuickNote Hosts (Food & Today, DC-P3FBW-009, DC-P3FBW-063) ----

private fun filterRemovedQuickNoteItems(base: QuickNoteState, removedIds: Set<String>): QuickNoteState {
    if (removedIds.isEmpty()) return base
    val keptIndices = base.itemIds.indices.filter { base.itemIds[it] !in removedIds }
    val nextIds = keptIndices.map { base.itemIds[it] }
    val nextKinds = keptIndices.mapNotNull { base.itemKinds.getOrNull(it) }
    val nextLabels = keptIndices.mapNotNull { base.evidenceLabels.getOrNull(it) }
    return base.copy(
        itemIds = nextIds,
        itemKinds = nextKinds,
        evidenceLabels = nextLabels,
        canSubmit = base.canSubmit && nextIds.isNotEmpty(),
    )
}

@Composable
internal fun QuickNoteSlotHost(
    selectedDate: LocalDate,
    origin: RouteOrigin,
    repo: WhoopRepository,
    onNavigate: (ConciergeNavTarget) -> Unit,
    onOpenFoodCapture: (FoodCaptureEntryMode) -> Unit,
    onDataMutated: () -> Unit,
) {
    var open by rememberSaveable(selectedDate, origin.name) { mutableStateOf(false) }
    if (!open) {
        GooseButton(
            label = "Quick note",
            kind = GooseButtonKind.Secondary,
            modifier = Modifier.fillMaxWidth().testTag("quick_note_entry_${origin.name}"),
        ) {
            open = true
        }
    } else {
        QuickNoteModalHost(
            selectedDate = selectedDate,
            origin = origin,
            repo = repo,
            onNavigate = onNavigate,
            onOpenFoodCapture = { mode ->
                open = false
                onOpenFoodCapture(mode)
            },
            onDataMutated = onDataMutated,
            onDismiss = { open = false },
        )
    }
}

@Composable
internal fun QuickNoteModalHost(
    selectedDate: LocalDate,
    origin: RouteOrigin,
    @Suppress("UNUSED_PARAMETER") repo: WhoopRepository,
    onNavigate: (ConciergeNavTarget) -> Unit = {},
    onOpenFoodCapture: (FoodCaptureEntryMode) -> Unit,
    onDataMutated: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clock = GooseSessionClocks.current().capture()
    val zone = clock.zone
    val dayIso = selectedDate.toString()
    val baseDraftSeed = rememberSaveable(dayIso, origin.name) { "note-${UUID.randomUUID()}" }
    var noteText by rememberSaveable(dayIso, origin.name) { mutableStateOf("") }
    var removedItemIds by rememberSaveable(dayIso, origin.name) { mutableStateOf(emptySet<String>()) }
    var uncertainCommit by rememberSaveable(dayIso, origin.name) { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val emptyReview = remember(dayIso, zone.id, baseDraftSeed) {
        QuickNoteState(
            generation = 0L,
            sourceRevision = 0L,
            dayISO = dayIso,
            zoneID = zone.id,
            source = origin.name,
            missingReasons = emptyList(),
            draftId = baseDraftSeed,
            note = "",
            canSubmit = false,
            itemIds = emptyList(),
            itemKinds = emptyList(),
            evidenceLabels = emptyList(),
        )
    }
    var rawState by remember(emptyReview) { mutableStateOf(emptyReview) }
    val state = remember(rawState, removedItemIds, uncertainCommit, saving, noteText) {
        val retained = if (rawState.note == noteText) filterRemovedQuickNoteItems(rawState, removedItemIds) else emptyReview
        val editable = !saving && !uncertainCommit
        retained.copy(note = noteText, editable = editable, canSubmit = editable && retained.canSubmit)
    }

    val submittedText = noteText
    LaunchedEffect(emptyReview, submittedText) {
        val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
        // Each edit (including clearing the field) invalidates the same staged draft.
        // Candidate IDs already identify the parsed text.
        val req = QuickNoteRequest(
            generation = generation,
            sessionId = sessionKey,
            sourceRevision = FoodAdapter.currentRevision(),
            nowSec = clock.epochSec,
            dayISO = dayIso,
            zoneID = zone.id,
            draftId = baseDraftSeed,
            captureEpochSec = clock.epochSec,
            text = submittedText,
            attachmentId = null,
        )
        val loaded = withContext(Dispatchers.IO) {
            try {
                (FoodAdapter.quickNote(req) as? Result.Ok)?.value
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
        }
        if (submittedText != noteText) return@LaunchedEffect
        rawState = (loaded?.let(::presentQuickNote) ?: emptyReview).copy(note = submittedText)
    }

    fun confirmNow() {
        // The sheet footer and the inline button must match the review still on screen,
        // even when an edit or removal arrived just before recomposition.
        if (saving || uncertainCommit || !state.canSubmit || state.note != noteText ||
            state.itemIds.isEmpty() || state != filterRemovedQuickNoteItems(rawState, removedItemIds)
        ) return
        saving = true
        problem = null
        scope.launch {
            val (sessionKey, generation) = ensureFoodAdapterHostBound(context)
            if (generation != state.generation) {
                saving = false
                problem = "Reopen this note in the current session."
                return@launch
            }
            val req = NoteCommitRequest(
                sessionId = sessionKey,
                generation = generation,
                dayISO = dayIso,
                zoneID = zone.id,
                // A restored open sheet retries the same operation even if Android lost the reply.
                operationId = "note-commit-$baseDraftSeed",
                expectedRevision = state.sourceRevision,
                draftId = state.draftId ?: baseDraftSeed,
                confirmedItemIds = state.itemIds,
            )
            val res = withContext(Dispatchers.IO) {
                try {
                    FoodAdapter.confirmNote(req)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    null
                }
            }
            saving = false
            when (res) {
                is Result.Ok -> {
                    onDataMutated()
                    onDismiss()
                }
                is Result.Err, null -> {
                    // A durable food receipt does not say whether every item of a mixed note settled.
                    // Refresh once and keep both confirm actions disabled on an uncertain result.
                    uncertainCommit = res == null || (res is Result.Err && res.error == CoreStoreError.UnknownCommit) ||
                        FoodAdapter.currentRevision() != req.expectedRevision
                    if (uncertainCommit) onDataMutated() else problem = "Note could not be confirmed."
                }
            }
        }
    }

    val handle: (QuickNoteIntent) -> Unit = handle@{ intent ->
        if (saving) return@handle
        if (uncertainCommit && intent.action !in listOf(PageAction.cancel, PageAction.dismiss, PageAction.back)) return@handle
        when (intent.action) {
            PageAction.edit -> intent.draftId?.let { updated ->
                if (updated != noteText) {
                    noteText = updated
                    removedItemIds = emptySet()
                    problem = null
                }
            }
            PageAction.delete -> {
                val itemId = intent.entityId
                if (!itemId.isNullOrBlank()) {
                    removedItemIds = removedItemIds + itemId
                }
            }
            PageAction.confirm, PageAction.save -> {
                if (intent.generation == state.generation && intent.dayISO == state.dayISO &&
                    intent.draftId == state.draftId && intent.reviewedItemIds == state.itemIds
                ) confirmNow()
            }
            PageAction.start -> {
                if (intent.entityId == "voice") {
                    onOpenFoodCapture(FoodCaptureEntryMode.Voice)
                } else {
                    onOpenFoodCapture(FoodCaptureEntryMode.Main)
                }
            }
            PageAction.openQuickNote -> onOpenFoodCapture(FoodCaptureEntryMode.Main)
            PageAction.selectItem -> when (intent.entityId) {
                "check_in" -> onNavigate(ConciergeNavTarget.JournalCheckIn)
                "photo", "camera", "label" -> onOpenFoodCapture(FoodCaptureEntryMode.LabelOcr)
                "barcode" -> onOpenFoodCapture(
                    FoodCaptureEntryMode.entries.firstOrNull { it.name.equals("Barcode", ignoreCase = true) }
                        ?: FoodCaptureEntryMode.Main,
                )
                "voice" -> onOpenFoodCapture(FoodCaptureEntryMode.Voice)
            }
            PageAction.cancel, PageAction.dismiss, PageAction.back -> onDismiss()
            else -> Unit
        }
    }
    DisposableEffect(handle) {
        FoodHostDispatcher.onQuickNote = handle
        onDispose {
            if (FoodHostDispatcher.onQuickNote === handle) FoodHostDispatcher.onQuickNote = null
        }
    }

    GooseCapturePage(
        title = "Quick note",
        dismiss = onDismiss,
        settings = { QuickNotePage(state = state, send = handle) },
        footer = {
            GooseSheetFooter(
                lines = emptyList(),
                buttons = listOf(
                    GooseSheetButton(
                        action = GooseAction(
                            label = if (saving) "Saving…" else "Confirm",
                            enabled = !saving && state.canSubmit && state.itemIds.isNotEmpty(),
                            run = ::confirmNow,
                        ),
                        kind = GooseButtonKind.Main,
                    ),
                ),
                problem = if (uncertainCommit) {
                    "Some items may have been saved. Check the journal before logging any missing items."
                } else problem,
                working = saving,
            )
        },
    )
}

// ---- Read-Only FoodDay Summary Slot for Trials (DC-P3FBW-430) ----

@Composable
internal fun ReadOnlyFoodDaySummaryRow(
    selectedDate: LocalDate,
    zone: ZoneId,
    onOpenFoodEnergy: () -> Unit,
) {
    val context = LocalContext.current
    val journalRev = rememberJournalRevision()
    val clock = GooseSessionClocks.current().capture()
    var state by remember(selectedDate, zone.id) { mutableStateOf<FoodDayState?>(null) }

    LaunchedEffect(selectedDate, zone.id, journalRev) {
        state = loadLiveFoodDayState(context, selectedDate.toString(), zone, clock.epochSec)
    }

    val summaryWords = when {
        state == null -> GooseMissing.NotLoaded.text
        state?.hasLoggedMeals == true -> "${state!!.totalKcal.roundToInt()} kcal" +
            (state?.proteinG?.let { " · ${it.roundToInt()} g protein" } ?: "")
        else -> GooseMissing.NotLogged.text
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S4),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        GooseListRow(
            title = "Food and meal timing",
            kind = GooseRowKind.Link(summaryWords),
            detail = state?.latestMealEpochSec?.let { sec ->
                val hm = Instant.ofEpochSecond(sec).atZone(zone).toLocalTime()
                "Last meal ${com.noop.domain.GooseClockText.of(hm.hour, hm.minute)}"
            },
            open = onOpenFoodEnergy,
        )
    }
}
