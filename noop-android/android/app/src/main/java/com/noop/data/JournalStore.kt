package com.noop.data

import com.noop.core.MetricSeries
import com.noop.core.StorePort
import com.noop.core.WeekBaselinesRequest
import com.noop.core.WearerBody
import com.noop.core.CoreWearerBody
import com.noop.readmodel.MetricId
import android.content.Context
import android.net.Uri
import com.noop.NoopApplication
import com.noop.ProcessSampleFood
import com.noop.alarm.PlannedBedtime
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.Bedtime
import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.ConfounderType
import com.noop.biohack.DoseEvent
import com.noop.biohack.DoseStack
import com.noop.biohack.DueTakeReceipt
import com.noop.biohack.JournalResult
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkActiveWindowSnapshot
import com.noop.core.CorePk
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkDayContextTag
import com.noop.biohack.PkDoseActivityDetailSnapshot
import com.noop.biohack.PkDoseNightContext
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.biohack.PkPreset
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkStepMarker
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.PkWorkoutSummaryRaw
import com.noop.biohack.SAMPLE_BODY
import com.noop.biohack.BiohackStoreHandle
import com.noop.biohack.levelUnitLabel
import com.noop.biohack.pk.DoseNightOnsetSource
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkForecast
import com.noop.biohack.pk.PkForecastTail
import com.noop.biohack.pk.PkOverlapNote
import com.noop.biohack.pk.PkOverlapNotes
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkSamplePoint
import com.noop.biohack.pk.PkSimilarDayMatcher
import com.noop.biohack.pk.PkSteadyState
import com.noop.core.CoreBiohack
import com.noop.core.CoreBodyContext
import com.noop.core.CoreBody
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreCompoundPlaces
import com.noop.core.CoreDailyRows
import com.noop.core.CoreDietPlan
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreEnergyPlan
import com.noop.core.CoreFood
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseWire
import com.noop.core.CoreJournal
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreUserInputs
import com.noop.core.CoreWorkoutRows
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.domain.GooseSessionClocks
import com.noop.domain.GooseLogic
import com.noop.domain.JournalIsolation
import com.noop.domain.LogicalDay
import com.noop.domain.localDayBoundsEpoch
import com.noop.domain.ReadContext
import com.noop.core.ReadResult
import com.noop.core.WeekBaselinesReply
import com.noop.domain.nightAfterDose
import com.noop.food.FoodDataPrefs
import com.noop.ingest.FoodHealthConnect
import com.noop.ingest.NutritionCsvImporter
import com.noop.prefs.NoopPrefs
import com.noop.prefs.dismissedTrainingWorkouts
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

typealias JournalFoodDay = CoreFood.Day
typealias JournalFoodMeal = CoreFood.Meal
typealias JournalFoodEntry = CoreFood.Entry
typealias JournalFoodItem = CoreFood.Item
typealias JournalFoodWeek = CoreFood.Week
typealias JournalFoodScore = CoreFood.Score
typealias JournalFoodScorePart = CoreFood.ScorePart
typealias JournalFoodGoals = CoreFood.Goals
typealias JournalFoodSentencePoint = CoreFood.SentencePoint
typealias JournalFoodNutrientReport = CoreFood.NutrientReport
typealias JournalDietPlan = CoreDietPlan.Plan
typealias JournalDietPlanPerson = CoreDietPlan.Person
typealias JournalDietPlanResolved = CoreDietPlan.Resolved
typealias JournalDietPlanDay = CoreDietPlan.PlanDay
typealias JournalDietPlanProgress = CoreDietPlan.Progress
typealias JournalDietPlanOutcome = CoreDietPlan.Outcome
typealias JournalDietPlanAdvice = CoreDietPlan.Advice
typealias JournalDietPlanAdviceReport = CoreDietPlan.AdviceReport
typealias JournalEnergyDetail = CoreEnergyDetail.Detail
typealias JournalEnergyPlan = CoreEnergyPlan.Plan
typealias JournalEnergyDailyBurn = CoreEnergyDetail.DailyBurn
typealias JournalEnergyPoint = CoreEnergyDetail.Point
typealias JournalBodySnapshot = CoreBody.Snapshot
typealias JournalReadNight = CoreRead.Night
typealias JournalReadMetric = CoreRead.Metric
typealias JournalFoodHabit = CoreFood.Habit
typealias JournalFoodComboSuggestion = CoreFood.ComboSuggestion
typealias JournalFoodSearchResult = CoreFood.SearchResult
typealias JournalFoodCartLine = CoreFood.CartLine
typealias JournalFoodEdit = CoreFood.Edit
typealias JournalFoodReversal = CoreFood.Reversal
internal typealias JournalFoodSupersededEdit = CoreFood.SupersededEdit
typealias JournalFoodNutrientRow = CoreFood.NutrientRow
typealias JournalDietPlanWeek = CoreDietPlan.Week
typealias JournalDietPlanSuggestion = CoreDietPlan.Suggestion
typealias JournalEnergySummary = CoreEnergyDetail.Summary
typealias JournalBodyReading = CoreBody.Reading

fun buildSampleReadNight(
    sleepStartSec: Long,
    sleepEndSec: Long,
    efficiency: Double?,
    restingHr: Int?,
    hrv: Double?,
    stages: List<Triple<String, Long, Long>>,
): JournalReadNight = CoreRead.Night(
    sleepStartSec,
    sleepEndSec,
    efficiency,
    restingHr,
    hrv,
    false,
    stages.map { st -> CoreRead.Night.Stage(st.first, st.second, st.third) },
)

/**
 * Sample-mode data adapter injected by `ui/presenter/JournalPresenter.kt` so `com.noop.data`
 * never imports `com.noop.ui.*` while routing Sample Mode strictly through `InMemoryBiohackStore`
 * and in-memory fixture data (zero live SQLite/prefs/Health-Connect writes).
 */
interface JournalSampleSource {
    val biohackStore: BiohackStore
    val sessionGeneration: Long
    val selectedDate: LocalDate

    /** What the one snapshot loader reads this sample session's body, meals, series and night through. */
    fun pkTelemetry(): PkTelemetrySource
    fun foodDay(dayIso: String): CoreFood.Day?
    fun allFoodDays(): List<CoreFood.Day>
    fun dailyMetrics(): List<DailyMetric>
    fun heartRateInRange(startSec: Long, endSec: Long): List<Pair<Long, Double>>
    fun sleepNight(day: LocalDate): CoreRead.Night?
    fun nextSleepStartSec(day: LocalDate): Long?
    fun mealEpochsForDays(dayKeys: List<String>): List<Long>
    fun workoutsInRange(startSec: Long, endSec: Long): List<WorkoutRow>
}

/**
 * Single non-UI data gateway & store for the M3 Journal Door (`Doses`, `DoseDetail`, `StackDetail`,
 * `Food`, `EnergyBalance`, `DietPlan`, and `DailyBehaviours`).
 *
 * - Owns canonical `GooseClock.logicalDay` (`04:00` rollover) bounds across all M3 features.
 * - Routes live PK reads through [CoreBiohack] (`biohack.snapshot24h`, `biohack.overlay`,
 *   `biohack.doseDetail`) and [CoreGoose], and Sample Mode through [JournalSampleSource].
 * - Preserves copied `alcoholG` & `fiberG` in Sample Mode via an in-memory session overlay.
 */
object JournalStore {
    init {
        com.noop.corebridge.FoodAdapter.journalGate = { call ->
            com.noop.biohack.BiohackFileGate.journal.swiftSide(call).also {
                com.noop.biohack.BiohackMutationSignal.noteCommitted()
            }
        }
    }


    private const val DAY_SEC = 86_400L
    private const val FORECAST_DAYS = 7
    private const val OVERLAY_FORECAST_DAYS = 14
    private const val MIN_VALID_HR_BPM = 25.0
    private const val MAX_VALID_HR_BPM = 240.0
    /** Swift `DoseNights.windowDays`: the nights a compound's page asks the core for. */
    private const val CORE_NIGHTS = 90
    private const val HISTORY_LOOKBACK_DAYS = 180L

    internal data class SampleExtraNutrients(
        val alcoholG: Double? = null,
        val fiberG: Double? = null,
    )

    private val sampleNutrientExtrasByGen = ConcurrentHashMap<Long, ConcurrentHashMap<String, SampleExtraNutrients>>()

    /** Canonical logical day (`04:00` rollover) for any epoch second in [zone]. */
    fun logicalDayOf(epochSec: Long, zone: ZoneId = GooseSessionClocks.current().zone): LocalDate =
        LogicalDay.of(Instant.ofEpochSecond(epochSec), zone)

    /** Inclusive seconds at the store boundary only. */
    fun logicalDayRange(date: LocalDate, zone: ZoneId = GooseSessionClocks.current().zone): LongRange =
        LogicalDay.window(date, zone)

    /** [BiologicalDayWindow.assumedBedtime]. No one planned it. */
    fun plannedBedtimeFor(day: LocalDate, zone: ZoneId = GooseSessionClocks.current().zone): Long = BiologicalDayWindow.assumedBedtime(day, zone)

    /** Calendar fetch grid covering any overlapping partial weeks of [month]. */
    fun calendarFetchWindow(month: YearMonth): Pair<LocalDate, LocalDate> {
        val first = month.atDay(1)
        val start = first.minusDays(((first.dayOfWeek.value - 1 + 7) % 7).toLong())
        val end = month.atEndOfMonth().let { last ->
            last.plusDays((7 - last.dayOfWeek.value).toLong())
        }
        return start to end
    }

    val foodWriteRevisions: StateFlow<Long>
        get() = CoreFood.writeRevisions

    val coreDataRevisions: StateFlow<Long>
        get() = CoreReaderState.dataRevision

    fun noteDoseJournalChanged() = CoreReaderState.noteDoseJournalChanged()

    fun noteDataChanged() = CoreReaderState.noteDataChanged()

    fun isSampleMode(context: Context): Boolean =
        NoopApplication.writerAdmissionOrNull(context)?.isSampleMode == true

    internal fun recordSampleExtraNutrients(
        sessionGeneration: Long,
        foodId: String,
        alcoholG: Double?,
        fiberG: Double?,
    ) {
        val cleanAlcohol = alcoholG?.takeIf { it.isFinite() && it > 0.0 }
        val cleanFiber = fiberG?.takeIf { it.isFinite() && it > 0.0 }
        if (cleanAlcohol == null && cleanFiber == null) return
        // Prune stale generations so in-memory state stays bounded across sample toggles.
        sampleNutrientExtrasByGen.keys.filter { it < sessionGeneration }.forEach { sampleNutrientExtrasByGen.remove(it) }
        val map = sampleNutrientExtrasByGen.getOrPut(sessionGeneration) { ConcurrentHashMap() }
        map[foodId] = SampleExtraNutrients(alcoholG = cleanAlcohol, fiberG = cleanFiber)
    }

    internal fun clearSampleExtraNutrientsForTest() {
        sampleNutrientExtrasByGen.clear()
    }

    fun applySampleNutrientExtras(sessionGeneration: Long, day: CoreFood.Day?): CoreFood.Day? {
        if (day == null) return null
        val extrasMap = sampleNutrientExtrasByGen[sessionGeneration] ?: return day
        if (extrasMap.isEmpty()) return day
        var touched = false
        val updatedMeals = day.meals.map { meal ->
            var mealTouched = false
            val updatedEntries = meal.entries.map { entry ->
                val extra = extrasMap[entry.id] ?: return@map entry
                mealTouched = true
                touched = true
                val nextTotals = entry.totals.toMutableMap()
                extra.alcoholG?.let { alc ->
                    nextTotals["alcohol_g"] = alc
                    nextTotals["alcohol"] = alc
                }
                extra.fiberG?.let { fib ->
                    nextTotals["fiber_g"] = fib
                    nextTotals["fiber"] = fib
                }
                entry.copy(totals = nextTotals)
            }
            if (!mealTouched) meal else meal.copy(entries = updatedEntries, totals = sumNutrientMaps(updatedEntries.map { it.totals }))
        }
        if (!touched) return day
        return day.copy(
            meals = updatedMeals,
            totals = sumNutrientMaps(updatedMeals.flatMap { it.entries }.map { it.totals }),
        )
    }

    private fun sumNutrientMaps(maps: List<Map<String, Double>>): Map<String, Double> {
        val out = linkedMapOf<String, Double>()
        for (m in maps) {
            for ((k, v) in m) {
                out[k] = (out[k] ?: 0.0) + v
            }
        }
        return out
    }

    // =========================================================================
    // DOSES & SUBSTANCES
    // =========================================================================

    data class DosesDayData(
        val snapshot24h: Pk24hSnapshot,
        val coreBiohack24h: CoreBiohack.Snapshot24hResponse?,
        val coreSubstances: CoreGooseWire.CoreSubstancesSnapshot?,
        val linkedBiomarkers: Map<String, BiomarkerReading>,
        val allDoses: List<DoseEvent>,
        val presets: List<PkPreset>,
        val inventory: List<PkInventoryItem>,
        val overlapNotes: List<PkOverlapNote>,
        val nowEpochSec: Long,
        /** The instant the on-board levels are for, when the day is over: its bedtime. Null for today, which reads now. */
        val levelAtEpochSec: Long? = null,
        /** Core's due stacks, scored lots, programs, rollups and adherence calendar (empty in sample mode). */
        val journalCore: JournalCoreBundle = JournalCoreBundle(),
    )

    data class DosesOverlayData(
        val overlay: PkOverlaySnapshot?,
        val coreOverlay: CoreBiohack.OverlayItem?,
        val dayContextTagsByIso: Map<String, Set<String>>,
        val stepMarkers: List<PkStepMarker>,
    )

    /**
     * The instant a day's levels are for once the day is over: its bedtime, or its end when none is known. Null while
     * the day is still running, when a level is for now. Doses and dose detail both ask here, so they agree.
     */
    fun pastDayLevelInstant(day: LocalDate, zone: ZoneId, bedtimeEpochSec: Long?, nowEpochSec: Long): Long? {
        val window = logicalDayRange(day, zone)
        return if (window.last < nowEpochSec) (bedtimeEpochSec ?: window.last).coerceIn(window.first, window.last) else null
    }

    suspend fun loadDosesDay(
        context: Context,
        day: LocalDate,
        zone: ZoneId,
        sample: JournalSampleSource? = null,
        reading: ReadContext = GooseSessionClocks.current().capture(zone),
    ): DosesDayData = withContext(Dispatchers.IO + reading.element()) {
        require(reading.zone == zone)
        val isSample = sample != null || isSampleMode(context)
        val appContext = context.applicationContext ?: context
        val store = sample?.biohackStore ?: BiohackStoreProvider.openOrShut(appContext)
        if (!isSample) {
            runCatchingCancellable { CoreRead.open(appContext) }
        }

        val dayRange = logicalDayRange(day, zone)
        val windowStart = dayRange.first
        val windowEnd = dayRange.last
        val nowEpochSec = reading.epochSec

        // One body for the page, resolved once: the wearer's measured weigh-in unless they typed a weight, else the
        // profile's, else 75 kg, and the sex they chose, never a guessed "male". Sample Mode keeps its declared
        // persona and sends no body, so the sample's drink stays on the core's standard body.
        val body = if (isSample) null else CoreBodyContext.forPk(appContext)
        val bodyContext = body?.forCurves() ?: SAMPLE_BODY

        // One PK snapshot for the day, built by the loader every other surface already reads (Today, Strain, Recovery,
        // Food). It reconciles the two days of food into the store, reads the lookback doses and builds the Kotlin
        // curves the Library chart, the honesty cards and Strain's substances block still draw. Every number this page
        // draws comes from the Swift answers below; the page no longer runs a second engine of its own.
        val loader = if (sample != null) {
            PkSnapshotLoader(
                store = sample.biohackStore,
                telemetry = sample.pkTelemetry(),
                ioDispatcher = Dispatchers.IO,
                catalogProvider = { CorePk.catalog(appContext) },
            )
        } else {
            PkSnapshotLoader.createOrShut(appContext)
        }
        val snapshot24h = loader.load24hSnapshot(day, zone, bodyContextOverride = bodyContext)
        val allCompounds = snapshot24h.allCompounds
        val activeSchedules = snapshot24h.activeSchedules
        val lookbackDoses = snapshot24h.lookbackDoses
        val allMealEpochs = snapshot24h.mealEpochsSec
        val maxHalfLifeHours = computeMaxHalfLifeHours(allCompounds, snapshot24h.overrides.values.toList())
        // One bedtime for the day, and both core calls take it: the bedtime logged for this day, else the planner's,
        // else none, exactly as the snapshot carries it. Not the onset of the night just measured, which for today is
        // yesterday evening's and would point the pre-sleep overlap notes at the wrong night.
        val bedtimeEpochSec = snapshot24h.plannedBedtimeEpochSec

        // A day that is over has no now. Its levels are read at its own bedtime, the instant the page's headline is for.
        val levelAtEpochSec = pastDayLevelInstant(day, zone, bedtimeEpochSec ?: BiologicalDayWindow.assumedBedtime(day, zone), nowEpochSec)
        val levelsAt = levelAtEpochSec ?: nowEpochSec

        // Evaluate Swift CoreBiohack.snapshot24h on live DB when available.
        val zoneRecord = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowEpochSec))
        val coreBiohack24h = if (!isSample && CoreBiohack.available) {
            runCatchingCancellable {
                CoreBiohack.snapshot24h(
                    CoreBiohack.Snapshot24hArgs(
                        dbPath = CoreBiohack.defaultDbPath(appContext),
                        zone = zoneRecord,
                        nowEpochSec = levelsAt,
                        riverStartEpochSec = windowStart,
                        riverEndEpochSec = windowEnd + 1L,
                        bedtimeEpochSec = bedtimeEpochSec,
                        mealEpochsSec = allMealEpochs,
                        forecastDays = FORECAST_DAYS,
                        maxLookbackHalfLifeHours = maxHalfLifeHours,
                        body = body,
                    ),
                )
            }.getOrNull()
        } else {
            null
        }

        // Which door answered: one engine per mode, never one behind the other.
        //
        // Live is the store-opening op and nothing else. A refused or failed call leaves no numbers and the page
        // draws its empty state; falling back to a second engine is what put two sets of numbers on one screen.
        //
        // Sample Mode is `goose.substancesCore`, and it is the engine there, not a fallback: it is the one Swift
        // entry that takes the doses as arguments instead of opening `goose_biohack.sqlite`, so a sample session
        // never reaches the wearer's own store and both modes still run one `SubstancesSnapshot.build`. The wearer's
        // own compounds and half-life overrides travel with the doses, or a custom compound would resolve to nothing.
        val coreSubstances = if (isSample) {
            if (!CoreGoose.available) {
                null
            } else {
                runCatchingCancellable {
                    CoreGoose.substancesCore(
                        CoreGooseWire.SubstancesInputs(
                            zone = zoneRecord,
                            riverStartEpochSec = windowStart,
                            riverEndEpochSec = windowStart + DAY_SEC,
                            nowEpochSec = levelsAt,
                            bedtimeEpochSec = bedtimeEpochSec,
                            doses = snapshot24h.doseInputsByCompoundId.values.flatten()
                                .filter { it.takenAtEpochSec <= windowStart + DAY_SEC }
                                .map { CoreGooseWire.DoseRecord.of(it) },
                            mealEpochsSec = allMealEpochs,
                            schedules = activeSchedules.map(CoreGooseWire.ScheduleRecord::of),
                            forecastDays = FORECAST_DAYS,
                            customCompounds = store.listCustomCompounds(),
                            compoundOverrides = snapshot24h.overrides.values.map {
                                CoreGooseWire.CompoundOverride(it.compoundId, it.overrideHalfLifeHours, it.note)
                            },
                            compoundPlaces = CoreCompoundPlaces.current,
                        ),
                    )
                }.getOrNull()
            }
        } else {
            coreBiohack24h?.toCoreSubstancesSnapshot()
        }

        val panels = store.listBiomarkerPanels()
        val linkedBiomarkers = resolveLinkedBiomarkers(allCompounds, panels)
        val selectedMonth = YearMonth.from(day)
        val calWindowStart = minOf(day.minusDays(HISTORY_LOOKBACK_DAYS), selectedMonth.atDay(1).minusDays(7L))
        val calWindowEnd = maxOf(day.plusDays(1L), selectedMonth.atEndOfMonth().plusDays(1L))
        val allDoses = store.dosesForWindow(
            calWindowStart.atStartOfDay(zone).toEpochSecond(),
            calWindowEnd.plusDays(1L).atStartOfDay(zone).toEpochSecond() - 1L,
        )
        val presets = store.listPresets()
        val inventory = store.listInventory()
        val overlapNotes = PkOverlapNotes.findOverlapsFromCurves(
            doses = lookbackDoses,
            curvesByCompoundId = snapshot24h.curvesByCompoundId,
            catalog = allCompounds,
            bedtimeEpochSec = snapshot24h.nocturnalNadir.sleepStartEpochSec,
        )
        val journalCore = if (isSample) {
            JournalCoreBundle()
        } else {
            val todayIso = reading.logicalDay.toString()
            // Vials, programs and sites are read as they are now. A past day's snapshot was asked about that day, so it
            // may not stand in for them (a vial that has expired since would read as good).
            JournalCoreReads.load(store, CoreBiohack.defaultDbPath(appContext), zone, nowEpochSec, todayIso, coreBiohack24h.takeIf { levelAtEpochSec == null })
        }

        DosesDayData(
            snapshot24h = snapshot24h,
            coreBiohack24h = coreBiohack24h,
            coreSubstances = coreSubstances,
            linkedBiomarkers = linkedBiomarkers,
            allDoses = allDoses,
            presets = presets,
            inventory = inventory,
            overlapNotes = overlapNotes,
            nowEpochSec = nowEpochSec,
            levelAtEpochSec = levelAtEpochSec,
            journalCore = journalCore,
        )
    }

    suspend fun loadCalendarDoses(
        context: Context,
        month: YearMonth,
        zone: ZoneId,
        sample: JournalSampleSource? = null,
    ): List<DoseEvent> = withContext(Dispatchers.IO) {
        val store = sample?.biohackStore ?: BiohackStoreProvider.openOrShut(context.applicationContext)
        val (fetchStart, fetchEnd) = calendarFetchWindow(month)
        val calStartSec = fetchStart.atStartOfDay(zone).toEpochSecond()
        val calEndSec = fetchEnd.plusDays(1L).atStartOfDay(zone).toEpochSecond() - 1L
        store.dosesForWindow(calStartSec, calEndSec)
    }

    suspend fun loadDosesOverlay(
        context: Context,
        compoundId: String,
        endDay: LocalDate,
        windowDays: Int,
        includeForecast: Boolean = true,
        zone: ZoneId = GooseSessionClocks.current().zone,
        sample: JournalSampleSource? = null,
        reading: ReadContext = GooseSessionClocks.current().capture(zone),
    ): DosesOverlayData = withContext(Dispatchers.IO + reading.element()) {
        require(reading.zone == zone)
        val isSample = sample != null || isSampleMode(context)
        val appContext = context.applicationContext ?: context
        val store = sample?.biohackStore ?: BiohackStoreProvider.openOrShut(appContext)
        if (!isSample) runCatchingCancellable { CoreRead.open(appContext) }

        val baseCatalog = CorePk.catalog(appContext)
        val customCompounds = store.listCustomCompounds()
        val overridesList = store.listCompoundOverrides()
        val overridesByLower = overridesList.associateBy { it.compoundId.lowercase(Locale.US) }
        val compound = resolveEffectiveCompound(compoundId, customCompounds, overridesByLower, baseCatalog)
            ?: return@withContext DosesOverlayData(null, null, emptyMap(), emptyList())

        val startDay = endDay.minusDays((windowDays - 1).toLong())
        val startIso = startDay.toString()
        val endIso = endDay.toString()
        val windowStartEpochSec = LogicalDay.start(startDay, zone)
        val windowEndEpochSec = LogicalDay.window(endDay, zone).last

        val effectiveMaxHalfLife = maxOf(
            compound.halfLifeHours ?: 0.0,
            overridesByLower[compound.id.lowercase(Locale.US)]?.overrideHalfLifeHours ?: 0.0,
        )
        val lookbackSec = PkSteadyState.recommendedLookbackSec(effectiveMaxHalfLife)
        val lookbackStartEpochSec = windowStartEpochSec - lookbackSec
        val lookbackDoses = store.dosesForWindowWithLookback(windowStartEpochSec, windowEndEpochSec, effectiveMaxHalfLife)
        val matchingEvents = lookbackDoses.filter { matchesCompound(it.compoundId, compound, baseCatalog) }
        val matchingInputs = matchingEvents.map { it.toPkDoseInput() }.filter { PkSnapshotLoader.isSolubleForSpec(it, compound) }

        val (dailyRhr, dailyHrv, daySummaries) = readDailySeriesAndSummaries(appContext, startIso, endIso, isSample, sample)
        val zoneRecord = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(windowEndEpochSec))
        val trendDays = (0 until windowDays).map { i ->
            val d = startDay.plusDays(i.toLong()).toString()
            CoreGooseWire.TrendsInputs.Day(
                dayIso = d,
                hrvMs = dailyHrv[d],
                restingHrBpm = dailyRhr[d],
            )
        }

        val coreOverlayItem = if (!isSample && CoreBiohack.available) {
            runCatchingCancellable {
                CoreBiohack.overlay(
                    CoreBiohack.OverlayArgs(
                        dbPath = CoreBiohack.defaultDbPath(appContext),
                        zone = zoneRecord,
                        endDayIso = endIso,
                        windowDays = windowDays,
                        compoundIds = listOf(compound.id),
                        days = trendDays,
                    ),
                ).overlays.firstOrNull { it.compoundId.equals(compound.id, ignoreCase = true) && it.days == windowDays }
            }.getOrNull()
        } else null

        val overlaySummary = PkEngine.evaluateBiometricOverlay(
            compound = compound,
            confirmedDoses = matchingInputs,
            dailyRhrBpm = dailyRhr,
            dailyHrvMs = dailyHrv,
            windowStartDayIso = startIso,
            windowEndDayIso = endIso,
            zone = zone,
        )

        val activeSchedule = store.activeSchedules().firstOrNull { matchesCompound(it.compoundId, compound, baseCatalog) }
        val forecastTail = if (includeForecast && activeSchedule != null) {
            runCatchingCancellable {
                adherentForecast(
                    compound, activeSchedule, windowEndEpochSec, zone,
                    // Back to the schedule's start, so a step that waits for its doses has them all to count.
                    doses = if (activeSchedule.startEpochSec >= lookbackStartEpochSec) matchingInputs else {
                        store.dosesForWindow(activeSchedule.startEpochSec, windowEndEpochSec)
                            .filter { matchesCompound(it.compoundId, compound, baseCatalog) }.map { it.toPkDoseInput() }
                    },
                    customCompounds = store.listCustomCompounds(),
                    overrides = store.listCompoundOverrides(),
                )
            }.getOrNull()
        } else null

        val curve = when (compound.model) {
            is KineticModel.TissueSaturation, is KineticModel.HomeostaticIntake, is KineticModel.TissueStore ->
                PkEngine.evaluateCurve(compound, matchingInputs, windowStartEpochSec, windowEndEpochSec)
            else -> null
        }
        val saturationTimeline = curve as? PkCurveResult.SaturationTimeline
        val nonKineticResult = curve as? PkCurveResult.NonKinetic
        val linkedBiomarker = nonKineticResult?.linkedBiomarkerKey?.let { key ->
            resolveLinkedBiomarkers(listOf(compound), store.listBiomarkerPanels())[compound.id]
        }

        val overlaySnap = PkOverlaySnapshot(
            compound = compound,
            windowStartDayIso = startIso,
            windowEndDayIso = endIso,
            windowDays = windowDays,
            lookbackStartEpochSec = lookbackStartEpochSec,
            confirmedDoses = matchingEvents,
            overlay = overlaySummary,
            forecastTail = forecastTail,
            activeSchedule = activeSchedule,
            saturationTimeline = saturationTimeline,
            nonKineticResult = nonKineticResult,
            linkedBiomarkerReading = linkedBiomarker,
        )

        val stepMarkers = if (isSample || !CoreBiohack.available || activeSchedule == null) emptyList() else {
            runCatchingCancellable {
                SchedulePhaseReads.stepMarkers(
                    activeSchedule, compound,
                    SchedulePhaseReads.load(CoreBiohack.defaultDbPath(appContext), activeSchedule, startDay, endDay, reading.epochSec, zone),
                    zone,
                )
            }.getOrDefault(emptyList())
        }
        val dayContextTags = buildWindowContextTags(
            startDay = startDay,
            endDay = endDay,
            doses = lookbackDoses,
            metabolicByIso = store.listMetabolicLogs().associateBy { it.date },
            daySummaries = daySummaries,
            zone = zone,
        )

        DosesOverlayData(
            overlay = overlaySnap,
            coreOverlay = coreOverlayItem,
            dayContextTagsByIso = dayContextTags,
            stepMarkers = stepMarkers,
        )
    }

    suspend fun updateDose(context: Context, dose: DoseEvent) = withContext(Dispatchers.IO) {
        check(!isSampleMode(context)) { "Live dose mutations blocked in Sample Mode." }
        BiohackStoreProvider.openOrShut(context.applicationContext).updateDose(dose)
        CoreReaderState.noteDoseJournalChanged()
    }

    suspend fun mutateBiohackStore(context: Context, block: (BiohackStore) -> Unit) = withContext(Dispatchers.IO) {
        com.noop.biohack.sayUnless(!isSampleMode(context)) { "Sample Mode: schedules, custom compounds, and overrides stay read-only." }
        val store = BiohackStoreProvider.openOrShut(context.applicationContext)
        block(store)
        CoreReaderState.noteDoseJournalChanged()
    }

    suspend fun saveDoseLive(context: Context, dose: DoseEvent, wasEditing: Boolean) = withContext(Dispatchers.IO) {
        check(!isSampleMode(context)) { "Live dose save blocked in Sample Mode." }
        BiohackStoreProvider.saveDose(context.applicationContext, dose, wasEditing)
        CoreReaderState.noteDoseJournalChanged()
    }

    suspend fun deleteDoseLive(context: Context, id: String, ticket: String, journalOnly: Boolean) = withContext(Dispatchers.IO) {
        check(!isSampleMode(context)) { "Live dose delete blocked in Sample Mode." }
        BiohackStoreProvider.deleteDose(context.applicationContext, id, ticket, journalOnly)
        CoreReaderState.noteDoseJournalChanged()
    }

    /** Takes due slots from the live store in one write ([BiohackStore.takeDue]). */
    suspend fun takeDueLive(context: Context, items: List<PkPendingScheduleItem>, nowMs: Long, zone: ZoneId): DueTakeReceipt =
        withContext(Dispatchers.IO) {
            check(!isSampleMode(context)) { "Live dose take blocked in Sample Mode." }
            val store = BiohackStoreProvider.openOrShut(context.applicationContext ?: context)
            try {
                store.takeDue(items.map { it.toConfirmation(Math.floorDiv(nowMs, 1_000L), zone) }, nowMs)
            } finally {
                CoreReaderState.noteDataChanged()
            }
        }

    /** Takes one Take back whole, vials included. */
    suspend fun undoTakeLive(context: Context, take: DueTakeReceipt, nowMs: Long): Boolean = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext false
        val undone = (BiohackStoreProvider.openOrNull(context.applicationContext ?: context, "taking a dose back")
            ?: return@withContext false).undoTake(take, nowMs)
        CoreReaderState.noteDoseJournalChanged()
        undone
    }

    suspend fun loadStrainPkActivities(
        context: Context,
        workoutStartTs: Long,
        workoutEndTs: Long,
        workoutDate: LocalDate,
        zone: ZoneId,
    ): Pair<PkActiveWindowSnapshot?, List<Long>> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val snap = runCatchingCancellable {
            PkSnapshotLoader.create(appContext)?.loadActiveAtWindow(workoutStartTs, workoutEndTs, workoutDate, zone)
        }.getOrNull()
        val ticks = runCatchingCancellable {
            (BiohackStoreProvider.openOrNull(appContext, "a workout's doses") ?: return@runCatchingCancellable emptyList())
                .dosesForWindow(workoutStartTs - 3_600L, workoutEndTs)
                .map { it.takenAtEpochSec }
                .distinct()
                .sorted()
        }.getOrDefault(emptyList())
        snap to ticks
    }

    suspend fun loadRecoveryPreSleepPk(
        context: Context,
        selectedDate: LocalDate,
        zone: ZoneId,
        readNights: ((fromSec: Long, toSec: Long) -> List<CoreRead.Night>)? = null,
    ): PkPreSleepContextSnapshot? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        runCatchingCancellable {
            CoreRead.open(appContext)
            // The night the wearer woke from on this day, as the page's score reads it: never the one that starts that evening.
            val mainNight = if (readNights != null) {
                readWakeDateNights(selectedDate, zone, readNights).routeNight(null)
            } else {
                when (val result = CoreRead.nightOfDayResult(selectedDate.toString())) {
                    is ReadResult.Ready -> result.value.night
                    is ReadResult.Failed -> return@runCatchingCancellable null
                    ReadResult.Missing -> null
                }
            }
            val loader = PkSnapshotLoader.createOrShut(appContext)
            if (mainNight != null) {
                loader.loadPreSleepContext(mainNight.startTs, mainNight.endTs, selectedDate, zone)
            } else {
                // No night was recorded. The evening's doses are still read, at the planned bedtime, and the answer says
                // there is no night so that nothing draws one.
                val evening = selectedDate.minusDays(1)
                val logged = BiohackStoreProvider.openOrShut(appContext).metabolicLog(evening.toString())?.bedtimeEpochSec
                val plannedBed = PlannedBedtime.of(appContext, evening, zone, logged).epochSec
                loader.loadPreSleepContext(plannedBed, selectedDate.atTime(7, 0).atZone(zone).toEpochSecond(), selectedDate, zone)
                    .copy(nightRecorded = false, rhrNadirOffsetHours = null)
            }
        }.getOrNull()
    }

    suspend fun loadHealthMonitorStepMarkers(
        context: Context,
        selectedDate: LocalDate,
        zone: ZoneId,
    ): PkMultiWeekStepMarkersSnapshot? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        runCatchingCancellable {
            val store = BiohackStoreProvider.openOrNull(appContext, "the step markers") ?: return@runCatchingCancellable null
            val end = selectedDate.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1
            if (store.dosesForWindow(0L, end).isEmpty()) return@runCatchingCancellable null
            PkSnapshotLoader.createOrShut(appContext).loadMultiWeekStepMarkers(windowDays = 30, endDay = selectedDate, zone = zone)
        }.getOrNull()
    }

    // =========================================================================
    // DOSE DETAIL & STACK DETAIL
    // =========================================================================

    data class DoseDetailData(
        val snapshot: PkDoseActivityDetailSnapshot?,
        val partialDose: DoseEvent?,
        val partialUnavailableContext: String?,
        val partialNotes: List<DoseSessionNote>,
        val allCompounds: List<PkCompoundSpec>,
        val overrides: Map<String, PkCompoundOverride>,
        val savedPresets: List<PkPreset>,
        val inventoryByCompoundId: Map<String, PkInventoryItem>,
        val measuredSleepHrSeries: List<Pair<Long, Double>>,
        val rhrNadirEpochSec: Long?,
        /** The core's lowest heart rate of the night after the dose. */
        val nightLowestBpm: Double? = null,
        val coreDoseDetail: CoreBiohack.DoseDetailResponse?,
        val vialInventory: PkInventoryItem?,
        val vialCapacityAmount: Double?,
        val activeSchedule: DoseSchedule?,
        val nightRhrDeltaBpm: Double?,
        val nightRhrSparkline: List<Float?>,
        val overlapNotes: List<PkOverlapNote>,
        val sevenDayBaselineNights: Int,
        val sevenDayBaselineHrv: Double?,
        val sevenDayBaselineRhr: Double?,
        val sevenDayBaselineSleepMin: Double?,
        val sevenDayBaselineDeepMin: Double?,
        /** The compound's doses, newest first: the latest [RECENT_DOSE_ROWS], and the open one wherever it falls. */
        val recentDoses: List<DoseEvent> = emptyList(),
        /** When the level is for, if the page is a day that is over; null when it is for now. */
        val levelAtEpochSec: Long? = null,
        /** The level at that instant, in the core's units ([CoreBiohack.DoseDetailResponse.displayUnitLabel] says which). */
        val levelCanonical: Double? = null,
        /** The core's sentence about the doses that are in no part of that level. */
        val levelLeftOut: String? = null,
        val baselineRead: ReadResult<WeekBaselinesReply> = ReadResult.Missing,
    )

    data class StackDetailData(
        val anchorDose: DoseEvent,
        val stack: DoseStack,
        val members: List<Pair<DoseEvent, DoseEvent?>>,
        val visits: List<Pair<DoseStack, Long>>,
        val nightRhr: Map<LocalDate, Int>?,
    )

    const val RECENT_DOSE_ROWS = 5

    /** The newest [RECENT_DOSE_ROWS] of [sameCompound] by time taken. The [open] dose is always listed, in its place. */
    fun recentDosesNewestFirst(open: DoseEvent, sameCompound: List<DoseEvent>): List<DoseEvent> {
        val ordered = (sameCompound.filter { it.id != open.id } + open).sortedByDescending { it.takenAtEpochSec }
        val shown = ordered.take(RECENT_DOSE_ROWS)
        return if (open in shown) shown else shown.dropLast(1) + open
    }

    suspend fun loadDoseDetail(
        context: Context,
        doseId: String,
        day: LocalDate,
        zone: ZoneId,
        sample: JournalSampleSource? = null,
        baselinePort: StorePort = StorePort,
        reading: ReadContext = GooseSessionClocks.current().capture(zone),
    ): DoseDetailData = withContext(Dispatchers.IO + reading.element()) {
        require(reading.zone == zone)
        val isSample = sample != null || isSampleMode(context)
        val appContext = context.applicationContext ?: context
        val store = sample?.biohackStore ?: BiohackStoreProvider.openOrShut(appContext)
        if (!isSample) runCatchingCancellable { CoreRead.open(appContext) }

        val baseCatalog = CorePk.catalog(appContext)
        val customCompounds = store.listCustomCompounds()
        val overridesList = store.listCompoundOverrides()
        val overridesByLower = overridesList.associateBy { it.compoundId.lowercase(Locale.US) }
        val allCompounds = resolveAllCompounds(customCompounds, overridesByLower, baseCatalog)
        val savedPresets = store.listPresets()
        val inventoryList = store.listInventory()
        val inventoryByCompoundId = inventoryList.associateBy { it.compoundId.lowercase(Locale.US) }

        // The dose that was opened, and no other: Edit and Delete on the page act on this row.
        val dose = store.getDoseById(doseId) ?: return@withContext DoseDetailData(
                snapshot = null, partialDose = null, partialUnavailableContext = null, partialNotes = emptyList(),
                allCompounds = allCompounds, overrides = overridesList.associateBy { it.compoundId },
                savedPresets = savedPresets, inventoryByCompoundId = inventoryByCompoundId,
                measuredSleepHrSeries = emptyList(), rhrNadirEpochSec = null,
                coreDoseDetail = null, vialInventory = null, vialCapacityAmount = null,
                activeSchedule = null, nightRhrDeltaBpm = null, nightRhrSparkline = emptyList(),
                overlapNotes = emptyList(), sevenDayBaselineNights = 0, sevenDayBaselineHrv = null,
                sevenDayBaselineRhr = null, sevenDayBaselineSleepMin = null, sevenDayBaselineDeepMin = null,
            )

        val doseZone = dose.captureZoneOr(zone)
        val doseLogicalDay = logicalDayOf(dose.takenAtEpochSec, doseZone)
        val nightWakeDate = nightAfterDose(dose.takenAtEpochSec, doseZone)
        val compound = resolveEffectiveCompound(dose.compoundId, customCompounds, overridesByLower, baseCatalog)
            ?: fallbackUnknownSpec(dose)

        val effectiveHalfLife = dose.overrideHalfLifeHours ?: compound.halfLifeHours
        val isLongActingWeekly = compound.model !is KineticModel.SaturableEthanol &&
            effectiveHalfLife != null &&
            effectiveHalfLife > PkSimilarDayMatcher.WEEKLY_LONG_ACTING_HALF_LIFE_HOURS

        val syncDays = listOf(doseLogicalDay.minusDays(1), doseLogicalDay, doseLogicalDay.plusDays(1)).distinct()
        val mealEpochsByDay = if (!isSample) {
            settleMealDays(appContext, syncDays)
        } else {
            syncDays.associate { d -> d.toString() to (sample?.mealEpochsForDays(listOf(d.toString())).orEmpty()) }
        }
        val doseDayIso = doseLogicalDay.toString()
        val doseDayMetabolic = store.metabolicLog(doseDayIso)
        val allMealEpochs = buildList {
            addAll(mealEpochsByDay.values.flatten())
            doseDayMetabolic?.lastMealEpochSec?.takeIf { it > 0L }?.let(::add)
        }.distinct().sorted()

        val nocturnalSleep = readNocturnalSleepAndHr(nightWakeDate, zone, isSample, sample)
        val bedtimeOfNight = if (isSample) Bedtime.withoutNights(doseLogicalDay, zone, doseDayMetabolic?.bedtimeEpochSec)
        else PlannedBedtime.of(appContext, doseLogicalDay, zone, doseDayMetabolic?.bedtimeEpochSec)
        val plannedBedtimeSec = bedtimeOfNight.epochSec
        val sleepStartSec = nocturnalSleep?.sleepStartSec ?: doseDayMetabolic?.bedtimeEpochSec
        val sleepEndSec = nocturnalSleep?.sleepEndSec

        val doseWindow = LogicalDay.window(doseLogicalDay, doseZone)
        val doseDayStart = doseWindow.first
        val doseDayEnd = doseWindow.last
        val provisionalStart = when {
            isLongActingWeekly -> dose.takenAtEpochSec - 6L * 3_600L
            compound.model is KineticModel.PhaseEnvelope -> dose.takenAtEpochSec - 1_800L
            compound.model is KineticModel.Bateman1Comp ||
                compound.model is KineticModel.BimodalRelease ||
                compound.model is KineticModel.SaturableEthanol -> dose.takenAtEpochSec - 3_600L
            else -> doseDayStart
        }
        val provisionalEnd = when {
            isLongActingWeekly -> dose.takenAtEpochSec + 7L * DAY_SEC
            compound.model is KineticModel.Bateman1Comp || compound.model is KineticModel.BimodalRelease ->
                maxOf(dose.takenAtEpochSec + 36L * 3_600L, sleepEndSec ?: (doseDayEnd + 8L * 3_600L))
            compound.model is KineticModel.SaturableEthanol ->
                maxOf(dose.takenAtEpochSec + 18L * 3_600L, sleepEndSec ?: (doseDayEnd + 8L * 3_600L))
            compound.model is KineticModel.PhaseEnvelope ->
                maxOf(dose.takenAtEpochSec + 24L * 3_600L, sleepEndSec ?: (doseDayEnd + 8L * 3_600L))
            else -> maxOf(doseDayEnd, sleepEndSec ?: doseDayEnd)
        }

        val maxHalfLife = maxOf(effectiveHalfLife ?: 0.0, computeMaxHalfLifeHours(listOf(compound), overridesList))
        val lookbackDoses = store.dosesForWindowWithLookback(provisionalStart, provisionalEnd, maxHalfLife)
        val sameCompoundInputs = lookbackDoses.asSequence()
            .filter { matchesCompound(it.compoundId, compound, baseCatalog) }
            .map { it.toPkDoseInput() }
            .filter { PkSnapshotLoader.isSolubleForSpec(it, compound) }
            .toList()

        // The same one body as the Doses day (`loadDosesDay`): the wearer's own, or the sample persona's.
        val bodyContext = if (isSample) SAMPLE_BODY else CoreBodyContext.forPk(appContext).forCurves()
        val initialCurve = PkEngine.evaluateCurve(
            compound = compound,
            doses = sameCompoundInputs,
            startEpochSec = provisionalStart,
            endEpochSec = provisionalEnd,
            stepSec = 300L,
            bodyContext = bodyContext,
            mealEpochsSec = allMealEpochs,
        )

        val activeWindowStart = dose.takenAtEpochSec
        val activeWindowEnd = when (initialCurve) {
            is PkCurveResult.SystemicMassCurve -> if (isLongActingWeekly) {
                dose.takenAtEpochSec + 72L * 3_600L
            } else {
                val clearHigh = initialCurve.clearBelowHighEpochSec
                    ?: initialCurve.clearBelowThresholdEpochSec
                    ?: (dose.takenAtEpochSec + ceil(3.0 * (effectiveHalfLife ?: 4.0) * 3_600.0).toLong())
                minOf(dose.takenAtEpochSec + 36L * 3_600L, maxOf(dose.takenAtEpochSec + 3_600L, clearHigh))
            }
            is PkCurveResult.EthanolBacCurve -> {
                val clearedSlow = initialCurve.clearedBySlowEpochSec ?: initialCurve.clearedByEpochSec ?: (dose.takenAtEpochSec + 8L * 3_600L)
                maxOf(dose.takenAtEpochSec + 3_600L, clearedSlow)
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                val endSlow = initialCurve.offsetEndSlowEpochSec ?: initialCurve.offsetEndNominalEpochSec ?: (dose.takenAtEpochSec + 12L * 3_600L)
                maxOf(dose.takenAtEpochSec + 3_600L, endSlow)
            }
            else -> maxOf(doseDayEnd, sleepEndSec ?: doseDayEnd)
        }
        val displayWindowEnd = when {
            isLongActingWeekly -> provisionalEnd
            compound.model is KineticModel.Bateman1Comp ||
                compound.model is KineticModel.BimodalRelease ||
                compound.model is KineticModel.SaturableEthanol ||
                compound.model is KineticModel.PhaseEnvelope -> {
                val floorEnd = maxOf(dose.takenAtEpochSec + 12L * 3_600L, sleepEndSec ?: (plannedBedtimeSec + 8L * 3_600L))
                minOf(provisionalEnd, maxOf(floorEnd, activeWindowEnd + 2L * 3_600L))
            }
            else -> provisionalEnd
        }
        val curve = if (displayWindowEnd < provisionalEnd && (
                initialCurve is PkCurveResult.SystemicMassCurve ||
                    initialCurve is PkCurveResult.EthanolBacCurve ||
                    initialCurve is PkCurveResult.PhaseEnvelopeCurve
                )
        ) {
            PkEngine.evaluateCurve(compound, sameCompoundInputs, provisionalStart, displayWindowEnd, 300L, bodyContext, allMealEpochs)
        } else initialCurve

        val sessionNotes = store.getDoseNotes(dose.id)
        val activeWorkouts = readWorkoutsInWindow(activeWindowStart, activeWindowEnd, isSample, sample)
        val windowHr = readHeartRateWindow(activeWindowStart, activeWindowEnd, isSample, sample)
            .filter { (_, bpm) -> bpm.isFinite() && bpm in MIN_VALID_HR_BPM..MAX_VALID_HR_BPM }
        val activeMeanHr = windowHr.takeIf { it.isNotEmpty() }?.map { it.second }?.average()
        val activePeakHr = windowHr.maxOfOrNull { it.second }

        val historyStartDay = doseLogicalDay.minusDays(HISTORY_LOOKBACK_DAYS)
        val historyFromIso = historyStartDay.toString()
        val nextDayIso = doseLogicalDay.plusDays(1).toString()
        val (_, _, summariesByIso) = readDailySeriesAndSummaries(appContext, historyFromIso, nextDayIso, isSample, sample)
        val metabolicByIso = store.listMetabolicLogs().associateBy { it.date }
        val historyStartSec = LogicalDay.start(historyStartDay, doseZone)
        val historyEndSec = LogicalDay.window(doseLogicalDay, doseZone).last
        val historyDoses = store.dosesForWindow(historyStartSec, historyEndSec)
        val dosesByLocalDayIso = historyDoses.groupBy { ev -> logicalDayOf(ev.takenAtEpochSec, ev.captureZoneOr(zone)).toString() }

        val computedNadir = nocturnalSleep?.let { night -> night.lowest?.let { (it.at - night.sleepStartSec) / 3_600.0 } }
        val effectiveNadir = computedNadir ?: doseDayMetabolic?.rhrNadirOffsetHours
        val effectiveBedtimeSec = sleepStartSec ?: plannedBedtimeSec
        val lastMealBeforeBed = allMealEpochs.filter { it in (effectiveBedtimeSec - 18L * 3_600L)..effectiveBedtimeSec }.maxOrNull()
        val mealGapMin = lastMealBeforeBed?.let { ((effectiveBedtimeSec - it) / 60L).coerceAtLeast(0L) }

        val doseDaySummary = summariesByIso[doseDayIso]
        // The night after the dose, or nothing yet. The row of the dose's own day is the night before it.
        val nightSummary = summariesByIso[nextDayIso]
        val doseDayTags = buildSingleDayContextTags(
            daySummary = doseDaySummary,
            nightSummary = nightSummary,
            metabolic = doseDayMetabolic,
            dayDoses = dosesByLocalDayIso[doseDayIso].orEmpty(),
            lastMealEpochSec = lastMealBeforeBed,
            bedtimeEpochSec = effectiveBedtimeSec,
        )

        val sleepOnsetSample = sampleCurveAtEpoch(curve, effectiveBedtimeSec)
        val thatNight = PkDoseNightContext(
            sleepStartEpochSec = sleepStartSec,
            sleepEndEpochSec = sleepEndSec,
            sleepPerfPct = nightSummary?.sleepPerfPct,
            asleepMinutes = nightSummary?.asleepMinutes,
            deepMinutes = nightSummary?.deepMinutes,
            remMinutes = nightSummary?.remMinutes,
            restingHrBpm = nightSummary?.restingHrBpm,
            hrvMs = nightSummary?.hrvMs,
            recoveryPct = nightSummary?.recoveryPct,
            rhrNadirOffsetHours = effectiveNadir,
            lastMealEpochSec = lastMealBeforeBed,
            lastMealToBedMinutes = mealGapMin,
            estimatedAtSleepOnsetLow = sleepOnsetSample?.first,
            estimatedAtSleepOnsetNominal = sleepOnsetSample?.second,
            estimatedAtSleepOnsetHigh = sleepOnsetSample?.third,
            estimatedAtSleepOnsetUnitLabel = compound.levelUnitLabel(),
            ethanolClearedFastEpochSec = (curve as? PkCurveResult.EthanolBacCurve)?.clearedByFastEpochSec,
            ethanolClearedNominalEpochSec = (curve as? PkCurveResult.EthanolBacCurve)?.clearedByEpochSec,
            ethanolClearedSlowEpochSec = (curve as? PkCurveResult.EthanolBacCurve)?.clearedBySlowEpochSec,
            contextTags = doseDayTags,
            wakeDate = nightWakeDate,
            onsetSource = when {
                nocturnalSleep?.sleepStartSec != null -> DoseNightOnsetSource.MEASURED
                doseDayMetabolic?.bedtimeEpochSec != null -> DoseNightOnsetSource.LOGGED_BEDTIME
                else -> DoseNightOnsetSource.PLANNED
            },
            isBedtimeAssumed = sleepStartSec == null && bedtimeOfNight.known == null,
        )
        val thisDayOutcome = PkDayBodyOutcome(
            dayIso = doseDayIso,
            sleepPerfPct = nightSummary?.sleepPerfPct,
            asleepMinutes = nightSummary?.asleepMinutes,
            deepMinutes = nightSummary?.deepMinutes,
            remMinutes = nightSummary?.remMinutes,
            restingHrBpm = nightSummary?.restingHrBpm,
            hrvMs = nightSummary?.hrvMs,
            recoveryPct = nightSummary?.recoveryPct,
            dayStrain = doseDaySummary?.dayStrain,
            rhrNadirOffsetHours = effectiveNadir,
            confounders = doseDayTags,
        )

        val outcomesByDayIso = linkedMapOf<String, PkDayBodyOutcome>()
        var cursorDay = historyStartDay
        while (cursorDay.isBefore(doseLogicalDay)) {
            val iso = cursorDay.toString()
            val nIso = cursorDay.plusDays(1).toString()
            val cur = summariesByIso[iso]
            val resolvedNight = summariesByIso[nIso]
            val meta = metabolicByIso[iso]
            if (resolvedNight != null || cur != null || meta != null) {
                outcomesByDayIso[iso] = PkDayBodyOutcome(
                    dayIso = iso,
                    sleepPerfPct = resolvedNight?.sleepPerfPct,
                    asleepMinutes = resolvedNight?.asleepMinutes,
                    deepMinutes = resolvedNight?.deepMinutes,
                    remMinutes = resolvedNight?.remMinutes,
                    restingHrBpm = resolvedNight?.restingHrBpm,
                    hrvMs = resolvedNight?.hrvMs,
                    recoveryPct = resolvedNight?.recoveryPct,
                    dayStrain = cur?.dayStrain,
                    rhrNadirOffsetHours = meta?.rhrNadirOffsetHours,
                    confounders = buildSingleDayContextTags(cur, resolvedNight, meta, dosesByLocalDayIso[iso].orEmpty(), meta?.lastMealEpochSec, meta?.bedtimeEpochSec),
                )
            }
            cursorDay = cursorDay.plusDays(1)
        }

        val normalizedTarget = if (dose.compoundId == compound.id) dose else dose.copy(compoundId = compound.id)
        val normalizedCandidates = historyDoses.asSequence()
            .filter { it.id != dose.id && matchesCompound(it.compoundId, compound, baseCatalog) }
            .map { if (it.compoundId == compound.id) it else it.copy(compoundId = compound.id) }
            .toList()
        val similarDays = PkSimilarDayMatcher.findSimilarDays(
            targetDose = normalizedTarget,
            candidateDoses = normalizedCandidates,
            outcomesByDayIso = outcomesByDayIso,
            compoundSpec = compound,
            zoneId = zone,
            maxLookbackDays = HISTORY_LOOKBACK_DAYS.toInt(),
            maxMatches = PkSimilarDayMatcher.DEFAULT_MAX_MATCHES,
        )

        val nowSec = reading.epochSec
        val recentDoses = recentDosesNewestFirst(
            open = dose,
            sameCompound = store.dosesForWindow(historyStartSec, nowSec + DAY_SEC).filter { matchesCompound(it.compoundId, compound, baseCatalog) },
        )
        // The page of a past day gives that day's level. A dose taken after bedtime is still inside its own level.
        val loggedBedtime = store.metabolicLog(day.toString())?.bedtimeEpochSec
        val bedtime = if (isSample) Bedtime.withoutNights(day, zone, loggedBedtime) else PlannedBedtime.of(appContext, day, zone, loggedBedtime)
        val levelAtEpochSec = pastDayLevelInstant(day, zone, bedtime.epochSec, nowSec)
            ?.let { maxOf(it, dose.takenAtEpochSec) }

        // Invoke CoreBiohack.doseDetail on live DB when available.
        val coreDoseDetail = if (!isSample && CoreBiohack.available) {
            runCatchingCancellable {
                CoreBiohack.doseDetail(
                    CoreBiohack.DoseDetailArgs(
                        dbPath = CoreBiohack.defaultDbPath(appContext),
                        zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec)),
                        compoundId = compound.id,
                        nowEpochSec = nowSec,
                        nightsBack = CORE_NIGHTS,
                        curveWindowHours = 24.0,
                        mealEpochsSec = allMealEpochs,
                        // The wearer's body, as the Doses day sends it, or alcohol reads one level there and another here.
                        body = CoreBodyContext.forPk(appContext),
                    ),
                )
            }.getOrNull()
        } else null

        // Only the level is read as of the past day. The vial, sites and history above stay as they are now.
        val levelAnswer = if (coreDoseDetail == null || levelAtEpochSec == null) coreDoseDetail else {
            runCatchingCancellable {
                CoreBiohack.doseDetail(
                    CoreBiohack.DoseDetailArgs(
                        dbPath = CoreBiohack.defaultDbPath(appContext),
                        zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec)),
                        compoundId = compound.id,
                        nowEpochSec = levelAtEpochSec,
                        curveWindowHours = 24.0,
                        mealEpochsSec = allMealEpochs,
                        body = CoreBodyContext.forPk(appContext),
                    ),
                )
            }.getOrNull()
        }

        val snap = PkDoseActivityDetailSnapshot(
            dose = dose,
            compound = compound,
            isLongActingWeekly = isLongActingWeekly,
            windowStartEpochSec = provisionalStart,
            windowEndEpochSec = displayWindowEnd,
            activeWindowStartEpochSec = activeWindowStart,
            activeWindowEndEpochSec = activeWindowEnd,
            curve = curve,
            mealEpochsSec = allMealEpochs,
            sessionNotes = sessionNotes,
            activeWorkouts = activeWorkouts,
            activeWindowMeanHrBpm = activeMeanHr,
            activeWindowPeakHrBpm = activePeakHr,
            daytimeStressMean = null,
            thatNight = thatNight,
            thisDayOutcome = thisDayOutcome,
            similarDays = similarDays,
            disclaimer = when (curve) {
                is PkCurveResult.EthanolBacCurve -> curve.disclaimer
                is PkCurveResult.PhaseEnvelopeCurve -> curve.disclaimer
                else -> null
            },
        )

        val measuredHr = nocturnalSleep?.hrPoints.orEmpty()
        val nadirEpoch = effectiveNadir?.let { offset ->
            sleepStartSec?.let { s -> (s + offset * 3_600.0).roundToLong() }
        }

        // 7-day baseline prior to doseLogicalDay
        val priorDays = (1L..7L).map { doseLogicalDay.minusDays(it) }
        val baselineDays = priorDays.mapNotNull { summariesByIso[it.toString()] }
        fun valuesOf(selector: (DaySummaryMetrics) -> Double?) =
            priorDays.mapNotNull { day -> summariesByIso[day.toString()]?.let(selector)?.let { day to it } }
        // The usual is the core's week: none on too few nights. Sample data has no core.
        val baselineRead = if (isSample) {
            ReadResult.Missing
        } else {
            baselinePort.weekBaselines(
                WeekBaselinesRequest(
                    shownDay = doseLogicalDay,
                    zone = doseZone,
                    series = listOf(
                        MetricSeries.fromPairs(MetricId.RestingHr, valuesOf { it.restingHrBpm }),
                        MetricSeries.fromPairs(MetricId.Hrv, valuesOf { it.hrvMs }),
                        MetricSeries.fromPairs(MetricId.SleepMinutes, valuesOf { it.asleepMinutes }),
                        MetricSeries.fromPairs(MetricId.DeepMinutes, valuesOf { it.deepMinutes }),
                    ),
                ),
            ).asWeekRead()
        }
        val usual = baselineRead.valueOrNull()
        val baselineRhr = usual?.mean(MetricId.RestingHr)
        val nightRhr = thatNight.restingHrBpm
        val rhrDelta = if (nightRhr != null && baselineRhr != null) nightRhr - baselineRhr else null
        val sparkEnd = nightWakeDate
        val nightSparkline = (13L downTo 0L).map { off ->
            summariesByIso[sparkEnd.minusDays(off).toString()]?.restingHrBpm?.toFloat()
        }

        val overlapNotes = PkOverlapNotes.findOverlapsFromCurves(
            doses = lookbackDoses,
            curvesByCompoundId = mapOf(compound.id to curve),
            catalog = allCompounds,
            bedtimeEpochSec = sleepStartSec,
        )

        val vialInv = inventoryByCompoundId[compound.id.lowercase(Locale.US)]
        val vialCapacity = vialInv?.remainingAmount?.takeIf { it.isFinite() && it > 0.0 }
        val activeSched = store.activeSchedules().firstOrNull { matchesCompound(it.compoundId, compound, baseCatalog) }

        DoseDetailData(
            snapshot = snap,
            partialDose = null,
            partialUnavailableContext = null,
            partialNotes = sessionNotes,
            allCompounds = allCompounds,
            overrides = overridesList.associateBy { it.compoundId },
            savedPresets = savedPresets,
            inventoryByCompoundId = inventoryByCompoundId,
            measuredSleepHrSeries = measuredHr,
            rhrNadirEpochSec = nadirEpoch,
            nightLowestBpm = nocturnalSleep?.lowest?.bpm,
            coreDoseDetail = coreDoseDetail,
            vialInventory = vialInv,
            vialCapacityAmount = vialCapacity,
            activeSchedule = activeSched,
            nightRhrDeltaBpm = rhrDelta,
            nightRhrSparkline = nightSparkline,
            overlapNotes = overlapNotes,
            baselineRead = baselineRead,
            sevenDayBaselineNights = baselineDays.size,
            sevenDayBaselineHrv = usual?.mean(MetricId.Hrv),
            sevenDayBaselineRhr = baselineRhr,
            sevenDayBaselineSleepMin = usual?.mean(MetricId.SleepMinutes),
            sevenDayBaselineDeepMin = usual?.mean(MetricId.DeepMinutes),
            recentDoses = recentDoses,
            levelAtEpochSec = levelAtEpochSec,
            levelCanonical = levelAnswer?.activeNowCanonical,
            levelLeftOut = levelAnswer?.dosesLeftOut?.text,
        )
    }

    suspend fun loadStackDetail(
        context: Context,
        stackId: String,
        zone: ZoneId,
        sample: JournalSampleSource? = null,
    ): StackDetailData? = withContext(Dispatchers.IO) {
        val isSample = sample != null || isSampleMode(context)
        val appContext = context.applicationContext ?: context
        val store = sample?.biohackStore ?: (BiohackStoreProvider.openOrNull(appContext, "a stack") ?: return@withContext null)
        val first = store.originalDose(stackId) ?: return@withContext null
        val stack = first.stack ?: return@withContext null
        val live = store.listAllDoses().associateBy { it.id }
        val members = stack.memberIds.mapNotNull { memberId ->
            val orig = store.originalDose(memberId) ?: return@mapNotNull null
            orig to live[memberId]
        }
        if (members.none { it.second != null }) return@withContext null
        val visits = live.values.mapNotNull { it.stack }.distinctBy { it.id }
            .filter { it.recipe.name == stack.recipe.name }
            .mapNotNull { s -> store.originalDose(s.id)?.let { s to it.takenAtEpochSec } }
            .sortedWith(compareByDescending<Pair<DoseStack, Long>> { it.second }.thenBy { it.first.id })
        val end = nightAfterDose(first.takenAtEpochSec, zone)
        val rhr = if (isSample && sample != null) {
            val start = end.minusDays(149)
            sample.dailyMetrics()
                .mapNotNull { m ->
                    val d = DayKey.parseOrNull(m.day) ?: return@mapNotNull null
                    val hr = m.restingHr ?: return@mapNotNull null
                    if (!d.isBefore(start) && !d.isAfter(end) && hr > 0) d to hr else null
                }.toMap()
        } else {
            val device = (appContext as? NoopApplication)?.activeDeviceId.orEmpty()
            runCatchingCancellable {
                CoreDailyRows.rows(end.minusDays(149).toString(), end.toString(), device)
                    ?.mapNotNull { row -> row.restingHr?.takeIf { it > 0 }?.let { LocalDate.parse(row.day) to it } }
                    ?.toMap()
            }.getOrNull()
        }
        StackDetailData(first, stack, members, visits, rhr)
    }

    // =========================================================================
    // FOOD, ENERGY BALANCE & DIET PLAN
    // =========================================================================

    data class FoodEnergyStoreData(
        val dayKey: String,
        val todayKey: String,
        val foodDay: CoreFood.Day?,
        val coreFoodDay: CoreGooseWire.FoodDaySnapshot?,
        val week: CoreFood.Week?,
        val goals: CoreFood.Goals?,
        val dietPlanDay: CoreDietPlan.PlanDay?,
        val dayComplete: Boolean,
        val sentence: List<CoreFood.SentencePoint>,
        val energyDetail: CoreEnergyDetail.Detail?,
        val energyPlan: CoreEnergyPlan.Plan?,
        val bodySnapshot: CoreBody.Snapshot?,
        val resolvedPlan: CoreDietPlan.Resolved?,
        val repeatableMeal: CoreFood.Meal?,
        /** Null when no weight was measured or entered. */
        val latestWeightKg: Double?,
        val profileSex: String,
        val oldDayBurn: CoreEnergyDetail.DailyBurn?,
        val priorFoodDays: List<CoreFood.Day>,
    )

    data class DietPlanStoreData(
        val dayKey: String,
        val todayKey: String,
        val person: CoreDietPlan.Person,
        val burnForPlan: Double?,
        val kcalPerKg: Double?,
        val plan: CoreDietPlan.Plan?,
        val resolved: CoreDietPlan.Resolved?,
        val planDay: CoreDietPlan.PlanDay?,
        val progress: CoreDietPlan.Progress?,
        val weeklyOutcome: CoreDietPlan.Outcome?,
        val weeklyAutoApplied: Boolean,
        val advice: CoreDietPlan.AdviceReport?,
        val weekNutrients: CoreFood.NutrientReport?,
        val dayNutrients: CoreFood.NutrientReport?,
        val pinnedNutrients: List<String>,
        val weekWithScore: CoreFood.Week?,
        val foodDataMode: String,
        val foodDay: CoreFood.Day?,
        val goals: CoreFood.Goals?,
        val energyDetail: CoreEnergyDetail.Detail?,
        val energyPlan: CoreEnergyPlan.Plan?,
        val bodySnapshot: CoreBody.Snapshot?,
        val baselineRead: ReadResult<WeekBaselinesReply> = ReadResult.Missing,
    )

    data class UnifiedBurnTelemetryData(
        val hrSamples: List<Pair<Long, Double>>,
        val mainNight: CoreRead.Night?,
        val nextNightStartSec: Long?,
        val naps: List<CoreRead.Nap>,
        val todayDoses: List<DoseEvent>,
        val allCompounds: List<PkCompoundSpec>,
        val curvesByCompoundId: Map<String, PkCurveResult>,
        /** The lowest heart rate of [mainNight] while asleep, as the core gives it. */
        val lowest: CoreRead.LowestHeartRate? = null,
        /** The journal is open and its doses of this day could not be read, so the ones above are not "no doses". */
        val dosesNotRead: Boolean = false,
    )

    suspend fun loadFoodEnergyData(
        context: Context,
        dayKey: String,
        zone: ZoneId,
        sample: JournalSampleSource? = null,
        reading: ReadContext = GooseSessionClocks.current().capture(zone),
    ): FoodEnergyStoreData = withContext(Dispatchers.IO + reading.element()) {
        require(reading.zone == zone)
        val isSample = sample != null || isSampleMode(context)
        val appContext = context.applicationContext ?: context
        if (isSample && sample != null) {
            val anchorDate = reading.logicalDay
            val activeDate = DayKey.parseOrNull(dayKey) ?: anchorDate
            val rawFoodDay = sample.foodDay(dayKey)
            val foodDay = applySampleNutrientExtras(sample.sessionGeneration, rawFoodDay)
            val weekDays = (6L downTo 0L).map { off ->
                val k = activeDate.minusDays(off).toString()
                val fd = applySampleNutrientExtras(sample.sessionGeneration, sample.foodDay(k))
                CoreFood.WeekDay(k, fd?.totals ?: emptyMap())
            }
            val week = CoreFood.Week(
                days = weekDays,
                loggedDays = weekDays.count { it.logged },
                score = CoreFood.Score(78.0, emptyList(), weekDays.count { it.logged }, 0.14),
            )
            val burn = foodDay?.otherKcal ?: 2180.0
            val goals = CoreFood.Goals(2250.0, "sample", burn, 0.0, 140.0, 230.0, 72.0)
            return@withContext FoodEnergyStoreData(
                dayKey = dayKey,
                todayKey = anchorDate.toString(),
                foodDay = foodDay,
                coreFoodDay = null,
                week = week,
                goals = goals,
                dietPlanDay = null,
                dayComplete = (foodDay?.meals?.isNotEmpty() == true) || ((foodDay?.totals?.get("energy_kcal") ?: 0.0) > 0.0),
                sentence = emptyList(),
                energyDetail = null,
                energyPlan = null,
                bodySnapshot = null,
                resolvedPlan = null,
                repeatableMeal = foodDay?.meals?.firstOrNull(),
                latestWeightKg = 74.0,
                profileSex = "male",
                oldDayBurn = CoreEnergyDetail.DailyBurn(dayKey, burn, 530.0),
                priorFoodDays = emptyList(),
            )
        }

        CoreRead.open(appContext)
        runCatchingCancellable { CoreFood.prepare() }
        val body = CoreWearerBody.read() ?: WearerBody()
        val sex = body.sex.orEmpty()

        val dismissed = runCatchingCancellable { dismissedTrainingWorkouts(appContext) }.getOrDefault(emptyList())
        val energyPlan = runCatchingCancellable { CoreEnergyPlan.plan(appContext, dismissed) }.getOrNull()
        val energyDetail = runCatchingCancellable { CoreEnergyDetail.read(appContext, dayKey, "sevenDay", dismissed) }.getOrNull()
        val todayKey = energyDetail?.today?.takeIf { it.isNotBlank() }
            ?: energyPlan?.today?.takeIf { it.isNotBlank() }
            ?: reading.logicalDay.toString()
        val foodDay = runCatchingCancellable { CoreFood.day(dayKey) }.getOrNull()
        val goals = runCatchingCancellable { loadFoodGoals(appContext, energyPlan) }.getOrNull()
        val dietPlan = runCatchingCancellable { CoreDietPlan.load(appContext) }.getOrNull()
        val burnForPlan = energyPlan?.measuredMeanKcal ?: energyPlan?.allDaysMeanKcal ?: energyPlan?.formulaTdeeKcal
        val person = CoreDietPlan.Person(body.weightKg, body.heightCm, body.ageYears, sex)
        val resolvedPlan = dietPlan?.let { p ->
            runCatchingCancellable { CoreDietPlan.resolve(p, person, burnForPlan, energyPlan?.observedKcalPerKg, dayKey) }.getOrNull()
        }
        val dietPlanDay = dietPlan?.let { p ->
            runCatchingCancellable { CoreDietPlan.day(p, person, burnForPlan, energyPlan?.observedKcalPerKg, energyPlan?.burnedByDay.orEmpty(), dayKey, dismissed) }.getOrNull()
        }
        val dayComplete = runCatchingCancellable { CoreDietPlan.isDayComplete(dayKey) }.getOrDefault(dietPlanDay?.dayComplete ?: false)
        val week = runCatchingCancellable { CoreFood.week(day = dayKey, today = todayKey, withScore = true, sex = sex) }.getOrNull()
        val activeDate = DayKey.parseOrNull(dayKey)

        // Wire Swift CoreGoose.foodDay directly (replaces FoodCoreStream.kt).
        val coreFoodDay = if (foodDay != null && activeDate != null && CoreGoose.available) {
            val entries = foodDay.meals.flatMap { it.entries }
            val startSec = activeDate.atStartOfDay(zone).toEpochSecond()
            val args = CoreGooseWire.FoodDayArgs(
                dayIso = activeDate.toString(),
                dayStartEpochSec = startSec,
                entries = entries.map(::toCoreFoodEntry),
                activeEnergy = toCoreActiveEnergy(energyDetail?.points.orEmpty(), startSec),
                weekEntries = emptyList(),
            )
            runCatchingCancellable { CoreGoose.foodDay(args) }.getOrNull()
        } else null

        val bodySnapshot = runCatchingCancellable { CoreBody.snapshot(appContext, days = 90, comparisonDays = 42) }.getOrNull()
        val oldDayBurn = if (energyDetail?.selected == null) {
            runCatchingCancellable { CoreEnergyDetail.burns(appContext, dayKey, dayKey, dismissed).firstOrNull() }.getOrNull()
        } else null

        val priorMeals = if (activeDate != null) {
            (1L..14L).asSequence()
                .mapNotNull { offset ->
                    runCatchingCancellable { CoreFood.day(DayKey.format(activeDate.minusDays(offset))) }.getOrNull()
                        ?.meals?.filter { it.entries.isNotEmpty() }?.takeIf { it.isNotEmpty() }
                }
                .firstOrNull().orEmpty()
        } else emptyList()
        val repeatableMeal = priorMeals.filter { it.entries.isNotEmpty() }.maxByOrNull { it.start }
            ?: foodDay?.meals.orEmpty().filter { it.entries.isNotEmpty() }.maxByOrNull { it.start }

        val latestWeightKg = bodySnapshot?.weighIns?.maxByOrNull { it.takenAt ?: DayKey.parseEpochMsOrNull(it.day) ?: 0L }?.value?.takeIf { it.isFinite() && it > 0.0 }
            ?: bodySnapshot?.weight?.lastOrNull()?.value?.takeIf { it.isFinite() && it > 0.0 }
            ?: body.weightKg

        FoodEnergyStoreData(
            dayKey = dayKey,
            todayKey = todayKey,
            foodDay = foodDay,
            coreFoodDay = coreFoodDay,
            week = week,
            goals = goals,
            dietPlanDay = dietPlanDay,
            dayComplete = dayComplete,
            sentence = emptyList(),
            energyDetail = energyDetail,
            energyPlan = energyPlan,
            bodySnapshot = bodySnapshot,
            resolvedPlan = resolvedPlan,
            repeatableMeal = repeatableMeal,
            latestWeightKg = latestWeightKg,
            profileSex = sex,
            oldDayBurn = oldDayBurn,
            priorFoodDays = emptyList(),
        )
    }

    suspend fun loadFoodSentence(
        context: Context,
        dayKey: String,
        targetProteinG: Double?,
        targetKcal: Double?,
        sample: JournalSampleSource? = null,
    ): List<CoreFood.SentencePoint> = withContext(Dispatchers.IO) {
        if (sample != null || isSampleMode(context)) return@withContext emptyList()
        val body = CoreWearerBody.read() ?: WearerBody()
        runCatchingCancellable {
            CoreFood.sentence(dayKey, targetProteinG, body.sex.orEmpty(), body.ageYears, body.weightKg, body.heightCm, targetKcal)
        }.getOrDefault(emptyList())
    }

    suspend fun loadFoodWeekDays(
        context: Context,
        monday: LocalDate,
        sample: JournalSampleSource? = null,
        calendarWeek: Boolean = true,
    ): Map<String, CoreFood.Day?> = withContext(Dispatchers.IO) {
        val today = GooseSessionClocks.current().capture().logicalDay
        val ordered = if (calendarWeek) {
            (0L..6L).map { offset -> monday.plusDays(offset) }
        } else {
            (6L downTo 0L).map { back -> monday.minusDays(back) }
        }
        if (sample != null || isSampleMode(context)) {
            return@withContext ordered.associate { date ->
                val key = DayKey.format(date)
                val day = if (date.isAfter(today)) {
                    null
                } else {
                    sample?.let { applySampleNutrientExtras(it.sessionGeneration, it.foodDay(key)) }
                }
                key to day
            }
        }
        readFoodWeekDays(context.applicationContext, monday, today = today, calendarWeek = calendarWeek)
    }

    suspend fun loadFoodHistoryDays(
        context: Context,
        todayKey: String,
        days: Long,
        sample: JournalSampleSource? = null,
    ): List<CoreFood.Day> = withContext(Dispatchers.IO) {
        if (sample != null || isSampleMode(context)) {
            return@withContext sample?.allFoodDays()?.mapNotNull { applySampleNutrientExtras(sample.sessionGeneration, it) }.orEmpty()
        }
        if (!com.noop.core.CoreRuntime.available) return@withContext emptyList()
        readFoodHistoryDays(context.applicationContext, todayKey, days)
    }

    suspend fun loadFoodCaptureProjection(
        context: Context,
        request: com.noop.readmodel.FoodCaptureRequest,
    ): com.noop.core.Result<com.noop.readmodel.FoodCaptureProjection, com.noop.core.CoreStoreError> =
        withContext(Dispatchers.IO) {
            openCoreReadBlocking(context)
            com.noop.corebridge.FoodAdapter.foodCapture(request)
        }

    /**
     * Loads the Diet Plan & Nutrients snapshot off-main (moved from `DietPlanLoader.kt` into `JournalStore`).
     * Includes the weekly adaptive auto-apply guard on live mode and strict Sample Mode isolation.
     */
    suspend fun loadDietPlanData(
        context: Context,
        dayKey: String,
        zone: ZoneId,
        sample: JournalSampleSource? = null,
        baselinePort: StorePort = StorePort,
        reading: ReadContext = GooseSessionClocks.current().capture(zone),
    ): DietPlanStoreData = withContext(Dispatchers.IO + reading.element()) {
        require(reading.zone == zone)
        val isSample = sample != null || isSampleMode(context)
        val appContext = context.applicationContext ?: context
        if (isSample && sample != null) {
            val todayDate = reading.logicalDay
            val todayKey = todayDate.toString()
            val anchorDate = DayKey.parseOrNull(dayKey) ?: todayDate
            val foodDay = applySampleNutrientExtras(sample.sessionGeneration, sample.foodDay(dayKey))
            val burn = foodDay?.otherKcal ?: 2180.0
            val goals = CoreFood.Goals(2250.0, "sample", burn, 0.0, 140.0, 230.0, 72.0)
            val weekDays = (6L downTo 0L).map { off ->
                val k = anchorDate.minusDays(off).toString()
                val fd = applySampleNutrientExtras(sample.sessionGeneration, sample.foodDay(k))
                CoreFood.WeekDay(k, fd?.totals ?: emptyMap())
            }
            val loggedCount = weekDays.count { it.logged }
            val weekWithScore = CoreFood.Week(
                days = weekDays,
                loggedDays = loggedCount,
                score = CoreFood.Score(78.0, emptyList(), loggedCount, 0.14),
            )
            return@withContext DietPlanStoreData(
                dayKey = dayKey,
                todayKey = todayKey,
                person = CoreDietPlan.Person(74.0, 178.0, 32, "male"),
                burnForPlan = burn,
                kcalPerKg = 29.5,
                plan = null,
                resolved = null,
                planDay = null,
                progress = null,
                weeklyOutcome = null,
                weeklyAutoApplied = false,
                advice = null,
                weekNutrients = null,
                dayNutrients = null,
                pinnedNutrients = emptyList(),
                weekWithScore = weekWithScore,
                foodDataMode = FoodDataPrefs.NONE,
                foodDay = foodDay,
                goals = goals,
                energyDetail = null,
                energyPlan = null,
                bodySnapshot = null,
            )
        }

        CoreRead.open(appContext)
        runCatchingCancellable { CoreFood.prepare() }
        val todayKey = DayKey.format(reading.civilDate)
        val body = CoreWearerBody.read() ?: WearerBody()
        val sex = body.sex.orEmpty()
        val person = CoreDietPlan.Person(weightKg = body.weightKg, heightCm = body.heightCm, age = body.ageYears, sex = sex)
        val dismissed = runCatchingCancellable { dismissedTrainingWorkouts(appContext) }.getOrDefault(emptyList())
        val energyPlan = runCatchingCancellable { CoreEnergyPlan.plan(appContext, dismissed) }.getOrNull()
        val energyDetail = runCatchingCancellable { CoreEnergyDetail.read(appContext, dayKey, "sevenDay", dismissed) }.getOrNull()
        val foodDay = runCatchingCancellable { CoreFood.day(dayKey) }.getOrNull()
        val goals = runCatchingCancellable { loadFoodGoals(appContext, energyPlan) }.getOrNull()
        val burnForPlan = energyPlan?.measuredMeanKcal ?: energyPlan?.allDaysMeanKcal ?: energyPlan?.formulaTdeeKcal
        val kcalPerKg = energyPlan?.observedKcalPerKg
        val burnedByDay = energyPlan?.burnedByDay.orEmpty()

        val plan = runCatchingCancellable { CoreDietPlan.load(appContext) }.getOrNull()
        val weeklyOutcome: CoreDietPlan.Outcome? = if (plan != null && plan.lastAdjustedDay != todayKey) {
            runCatchingCancellable { CoreDietPlan.weekly(plan, person, burnForPlan, kcalPerKg) }.getOrNull()
        } else {
            null
        }
        // DC-P3FBW-170: Never mutate or auto-save the coached weekly adjustment during a render-time read.
        // Targets remain at their persisted values until applyWeeklyDietPlanAdjustment succeeds under admission.
        val weeklyAutoApplied = false
        val resolved = plan?.let { p -> runCatchingCancellable { CoreDietPlan.resolve(p, person, burnForPlan, kcalPerKg, dayKey) }.getOrNull() }
        val planDay = plan?.let { p -> runCatchingCancellable { CoreDietPlan.day(p, person, burnForPlan, kcalPerKg, burnedByDay, dayKey, dismissed) }.getOrNull() }
        val progress = plan?.takeIf { !it.hideNumbers }?.let { p -> runCatchingCancellable { CoreDietPlan.progress(p, person, body = true) }.getOrNull() }
        val advice = plan?.let { p -> runCatchingCancellable { CoreDietPlan.advice(appContext, p, person, burnForPlan, kcalPerKg, burnedByDay, dismissed) }.getOrNull() }
        val targetKcal = planDay?.dayKcal?.takeIf { it.isFinite() && it > 0.0 }
            ?: resolved?.dayKcal?.takeIf { it.isFinite() && it > 0.0 }
            ?: goals?.kcal?.takeIf { it.isFinite() && it > 0.0 }
            ?: burnForPlan
        var baselineRead: ReadResult<WeekBaselinesReply> = ReadResult.Missing
        val weekNutrients = runCatchingCancellable { CoreFood.nutrients(dayKey, sex, body.ageYears, body.weightKg, body.heightCm, targetKcal, "week") }.getOrNull()
            ?.let { report ->
                // A week with too few logged days has no average, so no share of the reference either.
                // Unknown coverage (null) stays distinct from zero.
                val needed = DayKey.parseOrNull(dayKey)?.let { shownDay ->
                    baselinePort.weekBaselines(
                        WeekBaselinesRequest(
                            shownDay = shownDay,
                            zone = zone,
                            series = emptyList(),
                        ),
                    ).asWeekRead().also { baselineRead = it }.valueOrNull()?.weekNeeded?.takeIf { it > 0 }
                }
                if (needed != null && report.loggedDays >= needed) report
                else report.copy(rows = report.rows.map { it.copy(average = null) })
            }
        val dayNutrients = runCatchingCancellable { CoreFood.nutrients(dayKey, sex, body.ageYears, body.weightKg, body.heightCm, targetKcal, "day") }.getOrNull()
        val weekWithScore = runCatchingCancellable { CoreFood.week(dayKey, todayKey, withScore = true, sex = sex) }.getOrNull()
        val bodySnapshot = runCatchingCancellable { CoreBody.snapshot(appContext, days = 45) }.getOrNull()
        val prefs = FoodDataPrefs(appContext)

        DietPlanStoreData(
            dayKey = dayKey,
            todayKey = todayKey,
            person = person,
            burnForPlan = burnForPlan,
            kcalPerKg = kcalPerKg,
            plan = plan,
            resolved = resolved,
            planDay = planDay,
            progress = progress,
            weeklyOutcome = weeklyOutcome,
            weeklyAutoApplied = weeklyAutoApplied,
            advice = advice,
            baselineRead = baselineRead,
            weekNutrients = weekNutrients,
            dayNutrients = dayNutrients,
            pinnedNutrients = prefs.pinnedNutrients,
            weekWithScore = weekWithScore,
            foodDataMode = prefs.mode,
            foodDay = foodDay,
            goals = goals,
            energyDetail = energyDetail,
            energyPlan = energyPlan,
            bodySnapshot = bodySnapshot,
        )
    }

    /**
     * Copies meal entries into [targetDay]. In Sample Mode, writes solely to [ProcessWriterAdmission]
     * and preserves `alcoholG` (and `fiberG`) via [recordSampleExtraNutrients].
     */
    suspend fun copyMealEntriesToDay(
        context: Context,
        entryIds: List<String>,
        targetDay: String,
        zone: ZoneId,
        sample: JournalSampleSource? = null,
    ): Pair<Boolean, Boolean> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        if (sample != null || isSampleMode(appContext)) {
            val admission = NoopApplication.writerAdmissionOrNull(appContext) ?: return@withContext false to false
            val targetDate = DayKey.parseOrNull(targetDay) ?: return@withContext false to false
            val sessionGen = admission.sampleSession.value.sessionGeneration
            val idSet = entryIds.toSet()
            val allSourceDays = sample?.allFoodDays().orEmpty()
            val matches = allSourceDays.asSequence()
                .flatMap { day ->
                    val enriched = applySampleNutrientExtras(sessionGen, day) ?: day
                    enriched.meals.asSequence()
                }
                .flatMap { it.entries.asSequence() }
                .filter { it.id in idSet }
                .toList()
            if (matches.isEmpty()) return@withContext false to false
            var copiedAny = false
            for (entry in matches) {
                val time = Instant.ofEpochSecond(entry.loggedAt).atZone(zone).toLocalTime()
                val targetEpochSec = targetDate.atTime(time).atZone(zone).toEpochSecond()
                val kcal = entry.totals["energy_kcal"] ?: entry.totals["kcal"] ?: 0.0
                val protein = entry.totals["protein_g"] ?: entry.totals["protein"] ?: 0.0
                val carbs = entry.totals["carbs_g"] ?: entry.totals["carbs"] ?: 0.0
                val fat = entry.totals["fat_g"] ?: entry.totals["fat"] ?: 0.0
                val alcoholG = entry.totals["alcohol_g"] ?: entry.totals["alcohol"]
                val fiberG = entry.totals["fiber_g"] ?: entry.totals["fiber"]
                val logged = admission.logSampleFood(
                    name = entry.name,
                    grams = entry.grams ?: 100.0,
                    kcal = kcal,
                    proteinG = protein,
                    carbsG = carbs,
                    fatG = fat,
                    loggedAtEpochSec = targetEpochSec,
                    mealSlot = entry.meal,
                )
                if (logged != null) {
                    recordSampleExtraNutrients(sessionGen, logged.id, alcoholG = alcoholG, fiberG = fiberG)
                    copiedAny = true
                }
            }
            return@withContext copiedAny to copiedAny
        }

        CoreRead.open(appContext)
        var ok = false
        val rec = runCatchingCancellable {
            val rows = CoreFood.copy(entryIds, listOf(targetDay))
            if (rows.isNotEmpty()) {
                ok = true
                FoodHealthConnect.wrote(appContext, rows)
            }
        }.isSuccess
        ok to rec
    }

    suspend fun loadUnifiedBurnTelemetry(
        context: Context,
        date: LocalDate,
        zone: ZoneId,
        sample: JournalSampleSource? = null,
    ): UnifiedBurnTelemetryData = withContext(Dispatchers.IO) {
        val (dayStart, dayEnd) = localDayBoundsEpoch(date, zone)
        val isSample = sample != null || isSampleMode(context)
        val appContext = context.applicationContext ?: context
        val hrSamples = if (isSample && sample != null) {
            sample.heartRateInRange(dayStart, dayEnd)
        } else {
            runCatchingCancellable { CoreRead.heartRate(dayStart, dayEnd).map { it.ts to it.bpm } }.getOrDefault(emptyList())
        }
        val ofDay = if (isSample) null else runCatchingCancellable { CoreRead.nightOfDay(date.toString()) }.getOrNull()
        val mainNight = if (isSample && sample != null) sample.sleepNight(date) else ofDay?.night
        val nextNightStart = if (isSample && sample != null) {
            sample.nextSleepStartSec(date)
        } else {
            runCatchingCancellable {
                CoreRead.nights(date.atTime(18, 0).atZone(zone).toEpochSecond(), date.plusDays(1).atTime(12, 0).atZone(zone).toEpochSecond())
                    .maxByOrNull { it.endTs - it.startTs }?.startTs
            }.getOrNull()
        }
        val naps = if (isSample) emptyList() else runCatchingCancellable { CoreRead.naps(dayStart, dayEnd) }.getOrDefault(emptyList())
        // The day's burn is drawn without its doses when they cannot be read, and the chart says so.
        val read = try {
            JournalResult.Done(loadDosesDay(appContext, date, zone, sample).snapshot24h)
        } catch (error: Exception) {
            GooseStoreGateway.afterJournalError(appContext, "the day's burn", error)
        }
        val doses = read.orNull()
        UnifiedBurnTelemetryData(
            hrSamples = hrSamples,
            mainNight = mainNight,
            nextNightStartSec = nextNightStart,
            naps = naps,
            todayDoses = doses?.todayDoses.orEmpty(),
            allCompounds = doses?.allCompounds.orEmpty(),
            curvesByCompoundId = doses?.curvesByCompoundId.orEmpty(),
            lowest = ofDay?.lowest,
            dosesNotRead = read == JournalResult.Failed,
        )
    }

    suspend fun setFoodDayComplete(context: Context, dayKey: String, complete: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext false
        runCatchingCancellable {
            CoreDietPlan.setDayComplete(dayKey, complete)
            true
        }.getOrDefault(false)
    }

    suspend fun switchFoodFormula(context: Context, formula: String): Boolean = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext false
        runCatchingCancellable { CoreEnergyPlan.switchFormula(context.applicationContext, formula) }.getOrDefault(false)
    }

    suspend fun setFoodActivityLevel(context: Context, level: String): Boolean = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext false
        runCatchingCancellable {
            CoreEnergyPlan.setActivity(context.applicationContext, level)
            true
        }.getOrDefault(false)
    }

    suspend fun logBodyWeightKg(context: Context, kg: Double): Boolean = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext false
        runCatchingCancellable { CoreBody.logWeight(kg) }.getOrDefault(false)
    }

    suspend fun saveDietPlan(
        context: Context,
        plan: CoreDietPlan.Plan?,
        persistOverride: ((CoreDietPlan.Plan?) -> Boolean)? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext false
        val appContext = context.applicationContext ?: context
        val saved = runCatchingCancellable {
            if (persistOverride != null) {
                persistOverride(plan)
            } else {
                val ok = NoopPrefs.of(appContext).edit().let { editor ->
                    if (plan == null) editor.remove(CoreDietPlan.KEY) else editor.putString(CoreDietPlan.KEY, plan.json())
                    editor.commit()
                }
                ok
            }
        }.getOrDefault(false)
        if (saved) CoreReaderState.noteDataChanged()
        saved
    }

    /**
     * Admitted coached weekly target update (`DC-P3FBW-170`, `DC-P3FBW-543`).
     * Re-reads the persisted plan version, computes or verifies the pending outcome, persists
     * synchronously via `commit()`, and returns the updated plan ONLY when durable persistence succeeds.
     */
    suspend fun applyWeeklyDietPlanAdjustment(
        context: Context,
        todayKey: String,
        expectedLastAdjustedDay: String?,
        outcome: CoreDietPlan.Outcome,
        persistOverride: ((CoreDietPlan.Plan?) -> Boolean)? = null,
    ): CoreDietPlan.Plan? = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext null
        if (outcome.hold != null) return@withContext null
        val appContext = context.applicationContext ?: context
        val current = runCatchingCancellable { CoreDietPlan.load(appContext) }.getOrNull() ?: return@withContext null
        if (current.lastAdjustedDay != expectedLastAdjustedDay || current.lastAdjustedDay == todayKey) {
            return@withContext null
        }
        if (current.mode != "simple" || current.steering != "coached") return@withContext null
        val updated = current.copy(
            adjustmentKcal = current.adjustmentKcal + outcome.changeKcal,
            lastAdjustedDay = todayKey,
        )
        val persisted = saveDietPlan(appContext, updated, persistOverride = persistOverride)
        if (persisted) updated else null
    }

    suspend fun recordFoodIntakeKcal(context: Context, kcal: Double): Boolean = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext false
        runCatchingCancellable { CoreEnergyPlan.recordIntake(kcal) }.getOrDefault(false)
    }

    suspend fun savePinnedNutrients(context: Context, keys: List<String>) = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext
        FoodDataPrefs(context.applicationContext ?: context).pinnedNutrients = keys
        CoreReaderState.noteDataChanged()
    }

    suspend fun saveFoodDataMode(context: Context, mode: String) = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext
        val prefs = FoodDataPrefs(context.applicationContext ?: context)
        prefs.mode = mode
        if (mode == FoodDataPrefs.ONLINE) prefs.consent = true
        CoreReaderState.noteDataChanged()
    }

    /** What [block] reads in the journal. It may run twice, so it only reads ([BiohackStoreProvider.read]). */
    internal inline fun <T> readBiohackStore(context: Context, reader: String, block: (BiohackStore) -> T): JournalResult<T> =
        BiohackStoreProvider.read(context.applicationContext ?: context, reader, block)

    /** The journal for a write the wearer is waiting on; throws [com.noop.biohack.JournalShutException] while it is shut. */
    fun biohackStoreOrShut(context: Context): BiohackStore =
        BiohackStoreProvider.openOrShut(context.applicationContext ?: context)

    fun isLiveBiohackStore(store: BiohackStore): Boolean = BiohackStoreProvider.isLiveStore(store)

    fun liveBiohackStoreOwnerContext(store: BiohackStore): Context? = BiohackStoreProvider.liveOwnerContext(store)

    fun biohackStoreHandle(store: BiohackStore): BiohackStoreHandle? = BiohackStoreProvider.handleOf(store)

    fun isReadOnlyBiohackStore(store: BiohackStore): Boolean = BiohackStoreProvider.handleOf(store)?.isReadOnly == true

    fun biohackStoreGeneration(store: BiohackStore): Long? = BiohackStoreProvider.handleOf(store)?.generation

    fun openCoreReadBlocking(context: Context) {
        if (!isSampleMode(context)) CoreRead.open(context.applicationContext ?: context)
    }

    fun prepareFoodBlocking(): Boolean = CoreFood.prepare()
    fun readFoodDayBlocking(dayKey: String): CoreFood.Day? = CoreFood.day(dayKey)
    fun readFoodDayUncachedBlocking(dayKey: String): CoreFood.Day? = CoreFood.dayUncached(dayKey)
    fun readFoodRecentsBlocking(): List<Pair<CoreFood.Item, Double?>> = CoreFood.recents()
    fun readFoodFavouritesBlocking(): List<CoreFood.Item> = CoreFood.favourites()
    fun readFoodOwnBlocking(): List<CoreFood.Item> = CoreFood.own()
    fun readFoodHabitBlocking(dayKey: String, nowSec: Long): CoreFood.Habit? = CoreFood.habit(dayKey, nowSec)

    internal fun fixedFoodGoalKcal(context: Context): Double? =
        NoopPrefs.of(context).getFloat("food.goal.kcal", 0f).toDouble().takeIf { it.isFinite() && it > 0.0 }

    fun readFoodGoalsBlocking(
        measured: Double?,
        allDays: Double?,
        formula: Double?,
        delta: Double?,
        fixedKcal: Double?,
        protein: Double?,
        carbs: Double?,
        fat: Double?,
    ): CoreFood.Goals? = CoreFood.goals(measured, allDays, formula, delta, fixedKcal, protein, carbs, fat)

    fun searchFoodWithComboBlocking(query: String, limit: Int = 40): CoreFood.SearchResult = CoreFood.searchWithCombo(query, limit = limit)
    fun searchFoodOnlineBlocking(query: String, countries: List<String>, language: String): List<CoreFood.Item>? =
        CoreFood.onlineSearch(query, countries, language)
    fun saveOwnFoodBlocking(item: CoreFood.Item, origin: String): CoreFood.Item? = CoreFood.saveOwn(item, origin)
    fun coachEnrichBlocking(items: List<CoreFood.Item>): List<CoreFood.Item>? = CoreFood.coachEnrich(items)
    fun coachReadsPhotosBlocking(): Boolean = CoreFood.coachReadsPhotos()
    fun coachCartBlocking(description: String, imageBase64: String?): Pair<List<CoreFood.CartLine>, List<String>>? =
        CoreFood.coachCart(description, imageBase64)
    fun barcodeBlocking(code: String): CoreFood.Item? = CoreFood.barcode(code)
    fun onlineBarcodeBlocking(code: String, language: String): CoreFood.Item? = CoreFood.onlineBarcode(code, language)
    fun parseLabelBlocking(lines: List<String>): CoreFood.Label? = CoreFood.parseLabel(labelPer100Column(lines))
    fun makeRecipeBlocking(name: String, ids: List<String>, servings: Double, recipeId: String? = null): CoreFood.Item? =
        CoreFood.makeRecipe(name, ids, servings, recipeId)
    fun itemJsonBlocking(
        id: String,
        source: String,
        name: String,
        brand: String?,
        servingG: Double?,
        servingLabel: String?,
        per100g: Map<String, Double>,
        barcode: String?,
    ): CoreFood.Item = CoreFood.itemJson(id, source, name, brand, servingG, servingLabel, per100g, barcode)

    fun editFoodEntryBlocking(id: String, grams: Double?, atEpoch: Long?, meal: String?, changeMeal: Boolean): CoreFood.Edit? =
        CoreFood.edit(id, grams, atEpoch, meal, changeMeal)
    fun versionAfterMirrorBlocking(edit: CoreFood.Edit): CoreFood.Edit = CoreFood.versionAfterMirror(edit)
    fun revertFoodEditBlocking(expected: String, previous: String, recovering: Boolean): CoreFood.Reversal? =
        CoreFood.revertEdit(expected, previous, recovering)
    fun snapshotFoodEntriesBlocking(ids: List<String>): String = CoreFood.snapshotEntries(ids)
    fun restoreFoodEntriesBlocking(snapshot: String): List<CoreFood.Entry> = CoreFood.restoreEntries(snapshot)
    fun deleteFoodEntriesBlocking(ids: List<String>): CoreFood.Removed = CoreFood.delete(ids)
    fun takeBackFoodEntriesBlocking(ids: List<String>, doses: List<String>): CoreFood.TakenBack = CoreFood.takeBack(ids, doses)
    fun copyFoodEntriesBlocking(ids: List<String>, days: List<String>): List<CoreFood.Entry> = CoreFood.copy(ids, days)
    fun resolveDietPlanBlocking(
        plan: CoreDietPlan.Plan,
        person: CoreDietPlan.Person,
        burnForPlan: Double?,
        kcalPerKg: Double?,
        todayKey: String,
    ): CoreDietPlan.Resolved? = CoreDietPlan.resolve(plan, person, burnForPlan, kcalPerKg, todayKey)
    fun wearerBodyBlocking(): WearerBody = CoreWearerBody.read() ?: WearerBody()
    fun foodActivityLevelBlocking(context: Context): String =
        runCatching { CoreEnergyPlan.activity(context.applicationContext ?: context) }.getOrDefault("light")
    fun foodTargetKgPerWeekBlocking(context: Context): Double =
        runCatching { CoreEnergyPlan.targetKgPerWeek(context.applicationContext ?: context) }.getOrDefault(0.0)
    fun loadDietPlanBlocking(context: Context): CoreDietPlan.Plan? =
        runCatching { CoreDietPlan.load(context.applicationContext ?: context) }.getOrNull()
    fun computeDietPlanDayBlocking(
        plan: CoreDietPlan.Plan,
        person: CoreDietPlan.Person,
        burnForPlan: Double?,
        kcalPerKg: Double?,
        burnedByDay: Map<String, Double>,
        dayKey: String,
        dismissed: List<String>,
    ): CoreDietPlan.PlanDay? = CoreDietPlan.day(plan, person, burnForPlan, kcalPerKg, burnedByDay, dayKey, dismissed)
    fun loadEnergyPlanBlocking(context: Context, dismissed: List<String>): CoreEnergyPlan.Plan? =
        runCatching { CoreEnergyPlan.plan(context.applicationContext ?: context, dismissed) }.getOrNull()

    fun logFoodCartBlocking(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry> =
        CoreFood.logCart(lines, atEpochSec, mealSlot, origin = origin)

    fun logFoodQuickBlocking(
        name: String,
        kcal: Double,
        proteinG: Double?,
        carbsG: Double?,
        fatG: Double?,
        atEpochSec: Long,
        mealSlot: String?,
        origin: String,
    ): List<CoreFood.Entry> = CoreFood.quick(
        name = name, kcal = kcal, protein = proteinG, carbs = carbsG, fat = fatG,
        atEpoch = atEpochSec, meal = mealSlot, origin = origin,
    )

    suspend fun applyFoodHealthConnectWroteBlocking(context: Context, entries: List<CoreFood.Entry>) {
        if (entries.isNotEmpty()) FoodHealthConnect.wrote(context.applicationContext ?: context, entries)
    }

    suspend fun applyFoodHealthConnectRemovedBlocking(context: Context, entries: List<CoreFood.Entry>) {
        if (entries.isNotEmpty()) FoodHealthConnect.removed(context.applicationContext ?: context, entries)
    }

    suspend fun applyFoodHealthConnectReplacedBlocking(context: Context, old: CoreFood.Entry, new: CoreFood.Entry) {
        FoodHealthConnect.replaced(context.applicationContext ?: context, old = old, new = new)
    }

    fun readChargeProvenanceRangeBlocking(fromKey: String, toKey: String): Map<String, com.noop.analytics.ChargeProvenance> =
        runCatching { CoreChargeProvenance.forRange(fromKey, toKey).orEmpty().associateBy { it.day } }.getOrDefault(emptyMap())

    suspend fun readDailyRowsWithRepoFallbackBlocking(context: Context, fromKey: String, toKey: String, strapId: String) =
        withContext(Dispatchers.IO) {
            CoreDailyRows.rows(fromKey, toKey, strapId)
                ?: ((context.applicationContext as? NoopApplication)?.repository ?: WhoopRepository.from(context.applicationContext ?: context))
                    .recentDaysMergedSnapshot(strapId)
        }

    suspend fun readMergedJournalFromRepoBlocking(
        context: Context,
        strapId: String,
        fromKey: String,
        toKey: String,
    ): List<JournalEntry> = withContext(Dispatchers.IO) {
        val repo = (context.applicationContext as? NoopApplication)?.repository
            ?: WhoopRepository.from(context.applicationContext ?: context)
        JournalIsolation.readMerged(strapId, fromKey, toKey) { sourceId, from, to ->
            repo.journal(sourceId, from, to)
        }
    }

    fun readRepositoryImportedSourceIdsBlocking(strapId: String): List<String> =
        (listOf(strapId, CoreJournal.NATIVE_SOURCE) + WhoopRepository.importedSourceIdsFor(strapId)).distinct()
    fun readHeartRateBlocking(fromSec: Long, toSec: Long): List<Pair<Long, Double>> =
        runCatching { CoreRead.heartRate(fromSec, toSec).map { it.ts to it.bpm } }.getOrDefault(emptyList())
    fun readNightsBlocking(fromSec: Long, toSec: Long): List<CoreRead.Night> =
        runCatching { CoreRead.nights(fromSec, toSec) }.getOrDefault(emptyList())
    fun readNapsBlocking(fromSec: Long, toSec: Long): List<CoreRead.Nap> =
        runCatching { CoreRead.naps(fromSec, toSec) }.getOrDefault(emptyList())
    suspend fun importNutritionHealthConnect(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) {
            return@withContext Result.failure(IllegalStateException("Health Connect import is disabled in Sample Mode."))
        }
        runCatchingCancellable {
            val appContext = context.applicationContext ?: context
            CoreRead.open(appContext)
            FoodHealthConnect.importDays(appContext)
            CoreReaderState.noteDataChanged()
        }
    }

    suspend fun importNutritionCsv(context: Context, uri: Uri): ImportSummary = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) {
            return@withContext ImportSummary.failure("Nutrition", "CSV import is disabled in Sample Mode.")
        }
        runCatchingCancellable {
            val appContext = context.applicationContext ?: context
            CoreRead.open(appContext)
            val repo = (appContext as? NoopApplication)?.repository ?: WhoopRepository.from(appContext)
            val summary = NutritionCsvImporter.importCsv(appContext, uri, repo)
            if ((summary.counts["metricSeries"] ?: 0) > 0) {
                CoreReaderState.noteDataChanged()
            }
            summary
        }.getOrElse { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
            ImportSummary.failure("Nutrition", err.message ?: "CSV import failed")
        }
    }

    fun isSampleFoodAvailable(context: Context): Boolean =
        NoopApplication.writerAdmissionOrNull(context.applicationContext ?: context) != null

    fun sampleLoggedFoods(context: Context): List<ProcessSampleFood> =
        NoopApplication.writerAdmissionOrNull(context.applicationContext ?: context)
            ?.sampleSession?.value?.loggedFoods.orEmpty()

    fun removeSampleFoodBlocking(context: Context, id: String): Boolean =
        NoopApplication.writerAdmissionOrNull(context.applicationContext ?: context)
            ?.removeSampleFood(id) == true

    fun logSampleFoodBlocking(
        context: Context,
        name: String,
        grams: Double,
        kcal: Double,
        proteinG: Double,
        carbsG: Double,
        fatG: Double,
        loggedAtEpochSec: Long,
        mealSlot: String?,
    ): ProcessSampleFood? = NoopApplication.writerAdmissionOrNull(context.applicationContext ?: context)
        ?.logSampleFood(
            name = name,
            grams = grams,
            kcal = kcal,
            proteinG = proteinG,
            carbsG = carbsG,
            fatG = fatG,
            loggedAtEpochSec = loggedAtEpochSec,
            mealSlot = mealSlot,
        )

    fun restoreSampleFoodsBlocking(
        context: Context,
        foods: List<ProcessSampleFood>,
        unremoveIds: Set<String> = emptySet(),
    ): Boolean {
        val admission = NoopApplication.writerAdmissionOrNull(context.applicationContext ?: context) ?: return false
        admission.restoreSampleFoods(foods = foods, unremoveIds = unremoveIds)
        return true
    }

    internal fun readerScopeSnapshot() = CoreReaderState.readerScopeSnapshot()

    fun readMetricSeriesBlocking(
        context: Context,
        metric: CoreRead.Metric,
        startDay: String,
        endDay: String,
    ): List<CoreRead.Point> {
        if (isSampleMode(context)) return emptyList()
        openCoreReadBlocking(context)
        // A failed read is thrown on: with one outcome missing, the others would be compared by another count, and nobody told.
        return CoreRead.series(metric, startDay, endDay)
    }

    // =========================================================================
    // DAILY BEHAVIOURS & JOURNAL CHECK-IN
    // =========================================================================

    suspend fun readBehaviourCatalogQuestions(
        context: Context,
        sourceIds: List<String>,
        activeDate: LocalDate,
        today: LocalDate,
    ): List<String> = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext emptyList()
        val store = CoreUserInputs(context.applicationContext)
        CoreJournal.distinctQuestions(sourceIds) ?: run {
            val from = DayKey.format(activeDate.minusDays(CoreJournal.CATALOG_FALLBACK_WINDOW_DAYS))
            val to = DayKey.format(maxOf(activeDate, today.plusDays(1)))
            sourceIds.flatMap { id -> store.journal(id, from, to).map { it.question } }.distinct()
        }
    }

    suspend fun readBehaviourDay(
        context: Context,
        strapId: String,
        dayKey: String,
    ): List<JournalEntry> = withContext(Dispatchers.IO) {
        val store = CoreUserInputs(context.applicationContext)
        JournalIsolation.readMerged(strapId, dayKey, dayKey, store::journal)
    }

    // =========================================================================
    // PRIVATE HELPERS (PURE / IO-SCOPED)
    // =========================================================================

    private fun loadFoodGoals(context: Context, energyPlan: CoreEnergyPlan.Plan?): CoreFood.Goals? {
        val prefs = NoopPrefs.of(context)
        fun pct(key: String): Double? = if (prefs.contains(key)) prefs.getFloat(key, 0f).toDouble() else null
        val fixedKcal = fixedFoodGoalKcal(context)
        return CoreFood.goals(
            measured = energyPlan?.measuredMeanKcal,
            allDays = energyPlan?.allDaysMeanKcal,
            formula = energyPlan?.formulaTdeeKcal,
            delta = energyPlan?.dailyDeltaKcal,
            fixedKcal = fixedKcal,
            protein = pct("food.goal.proteinPercent"),
            carbs = pct("food.goal.carbsPercent"),
            fat = pct("food.goal.fatPercent"),
        )
    }

    private fun toCoreFoodEntry(e: CoreFood.Entry) = CoreGooseWire.FoodEntry(
        id = e.id,
        loggedAtEpochSec = e.loggedAt,
        name = e.name,
        brand = e.brand,
        grams = e.grams,
        kcal = e.totals["energy_kcal"] ?: 0.0,
        proteinG = e.totals["protein_g"] ?: 0.0,
        carbsG = e.totals["carbs_g"] ?: 0.0,
        fatG = e.totals["fat_g"] ?: 0.0,
        fiberG = e.totals["fiber_g"],
        alcoholG = e.totals["alcohol_g"],
    )

    private fun toCoreActiveEnergy(points: List<CoreEnergyDetail.Point>, dayStartSec: Long): List<CoreGooseWire.ActiveEnergy> {
        fun startSec(p: CoreEnergyDetail.Point) =
            if (p.start > 1_000_000_000.0) p.start.roundToLong() else dayStartSec + p.start.roundToLong()
        val sorted = points.filter { it.start.isFinite() && it.kcalPerMinute.isFinite() && it.kcalPerMinute >= 0.0 }.sortedBy(::startSec)
        return sorted.mapIndexed { i, p ->
            val start = startSec(p)
            val dur = if (p.duration.isFinite() && p.duration > 0.0) p.duration else {
                val next = sorted.getOrNull(i + 1)?.let(::startSec) ?: (start + 300L)
                (next - start).coerceIn(60L, 3_600L).toDouble()
            }
            CoreGooseWire.ActiveEnergy(CoreGooseWire.Span(start, start + dur.roundToLong()), p.kcalPerMinute * dur / 60.0)
        }
    }

    /** Has the core work out the meals' doses of [days] before they are read, and returns each day's meal times. */
    private fun settleMealDays(context: Context, days: List<LocalDate>): Map<String, List<Long>> {
        val out = linkedMapOf<String, List<Long>>()
        for (d in days.distinct()) {
            val iso = d.toString()
            // When the core cannot read the meals it throws, and no dose is touched.
            runCatching { CoreFood.settleMealDoses(context, iso) }
            val entries = runCatching { CoreFood.day(iso)?.meals?.flatMap { it.entries } }.getOrNull() ?: continue
            out[iso] = entries.map { it.loggedAt }.filter { it > 0L }.distinct().sorted()
        }
        return out
    }

    private fun resolveAllCompounds(
        customCompounds: List<PkCompoundSpec>,
        overridesByLower: Map<String, PkCompoundOverride>,
        baseCatalog: List<PkCompoundSpec>,
    ): List<PkCompoundSpec> {
        val merged = LinkedHashMap<String, PkCompoundSpec>()
        for (spec in baseCatalog) merged[spec.id.lowercase(Locale.US)] = applyOverrideIfPresent(spec, overridesByLower)
        for (custom in customCompounds) merged[custom.id.lowercase(Locale.US)] = applyOverrideIfPresent(custom, overridesByLower)
        return merged.values.toList()
    }

    private fun resolveEffectiveCompound(
        compoundId: String,
        customCompounds: List<PkCompoundSpec>,
        overridesByLower: Map<String, PkCompoundOverride>,
        baseCatalog: List<PkCompoundSpec>,
    ): PkCompoundSpec? {
        val trimmed = compoundId.trim()
        if (trimmed.isEmpty()) return null
        val cat = ClinicalCatalog.findByIdOrAlias(customCompounds, trimmed)
            ?: ClinicalCatalog.findByIdOrAlias(baseCatalog, trimmed)
            ?: ClinicalCatalog.findByIdOrAlias(trimmed)
            ?: return null
        return applyOverrideIfPresent(cat, overridesByLower)
    }

    private fun applyOverrideIfPresent(spec: PkCompoundSpec, overridesByLower: Map<String, PkCompoundOverride>): PkCompoundSpec {
        val ov = overridesByLower[spec.id.lowercase(Locale.US)] ?: return spec
        val hl = ov.overrideHalfLifeHours
        val updatedModel = when (val m = spec.model) {
            is KineticModel.Bateman1Comp -> m.copy(halfLifeHours = hl)
            is KineticModel.BimodalRelease -> m.copy(halfLifeHours = hl)
            else -> m
        }
        return spec.copy(
            model = updatedModel,
            provenance = spec.provenance.copy(
                sourceTier = PkProvenanceTier.USER_OVERRIDE,
                citation = "Personal half-life override (${ov.overrideHalfLifeHours} h)",
            ),
        )
    }

    private fun matchesCompound(candidateId: String, target: PkCompoundSpec, baseCatalog: List<PkCompoundSpec>): Boolean {
        if (candidateId.equals(target.id, ignoreCase = true)) return true
        val resolved = ClinicalCatalog.findByIdOrAlias(baseCatalog, candidateId)
            ?: ClinicalCatalog.findByIdOrAlias(candidateId)
        return resolved?.id?.equals(target.id, ignoreCase = true) == true
    }

    private fun computeMaxHalfLifeHours(compounds: List<PkCompoundSpec>, overrides: List<PkCompoundOverride>): Double =
        maxOf(
            compounds.mapNotNull { it.halfLifeHours }.maxOrNull() ?: 24.0,
            overrides.maxOfOrNull { it.overrideHalfLifeHours } ?: 24.0,
        )

    private data class NocturnalSleepHr(
        val sleepStartSec: Long, val sleepEndSec: Long, val hrPoints: List<Pair<Long, Double>>,
        /** The core's lowest heart rate of this night while asleep. */
        val lowest: CoreRead.LowestHeartRate? = null,
    )

    private fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId, isSample: Boolean, sample: JournalSampleSource?): NocturnalSleepHr? {
        if (isSample && sample != null) {
            val night = sample.sleepNight(day) ?: return null
            val hr = sample.heartRateInRange(night.startTs, night.endTs)
            return NocturnalSleepHr(night.startTs, night.endTs, hr)
        }
        val ofDay = runCatchingCancellable { CoreRead.nightOfDay(day.toString()) }.getOrNull()
        val mainNight = ofDay?.night ?: return null
        val hr = runCatchingCancellable { CoreRead.heartRate(mainNight.startTs, mainNight.endTs).map { it.ts to it.bpm } }.getOrDefault(emptyList())
        return NocturnalSleepHr(mainNight.startTs, mainNight.endTs, hr, ofDay.lowest)
    }

    internal data class DaySummaryMetrics(
        val dayIso: String,
        val sleepPerfPct: Double? = null,
        val asleepMinutes: Double? = null,
        val deepMinutes: Double? = null,
        val remMinutes: Double? = null,
        val restingHrBpm: Double? = null,
        val hrvMs: Double? = null,
        val recoveryPct: Double? = null,
        /** WHOOP's 0–21 Strain: `HIGH_STRAIN` compares on it. Built only by [daySummaryOf], which converts the stored Effort. */
        val dayStrain: Double? = null,
        val feverFlagged: Boolean = false,
    )

    /** A stored daily row's summary. [DailyMetric.strain] is the stored 0–100 Effort; it is converted here, once. */
    internal fun daySummaryOf(m: DailyMetric): DaySummaryMetrics = DaySummaryMetrics(
        m.day, m.efficiency, m.totalSleepMin, m.deepMin, m.remMin, m.restingHr?.toDouble(), m.avgHrv, m.recovery,
        GooseLogic.effortToWhoopStrain(m.strain),
    )

    /** The core's day read as a summary. [CoreRead.Day.effort] is the stored 0–100 Effort; it is converted here, once. */
    internal fun daySummaryOf(row: CoreRead.Day): DaySummaryMetrics = DaySummaryMetrics(
        row.day, row.efficiency, row.sleepMinutes, row.deepMinutes, row.remMinutes, row.restingHr?.toDouble(), row.hrv, row.charge,
        GooseLogic.effortToWhoopStrain(row.effort),
    )

    private fun readNightSummary(day: LocalDate, isSample: Boolean, sample: JournalSampleSource?): DaySummaryMetrics? {
        val iso = day.toString()
        if (isSample && sample != null) {
            val m = sample.dailyMetrics().firstOrNull { it.day == iso } ?: return null
            return daySummaryOf(m)
        }
        val row = runCatching { CoreRead.day(iso) }.getOrNull() ?: return null
        return daySummaryOf(row).copy(dayIso = iso)
    }

    private fun readDailySeriesAndSummaries(
        context: Context,
        startIso: String,
        endIso: String,
        isSample: Boolean,
        sample: JournalSampleSource?,
    ): Triple<Map<String, Double>, Map<String, Double>, Map<String, DaySummaryMetrics>> {
        val rhr = linkedMapOf<String, Double>()
        val hrv = linkedMapOf<String, Double>()
        val summaries = linkedMapOf<String, DaySummaryMetrics>()
        if (isSample && sample != null) {
            for (m in sample.dailyMetrics()) {
                if (m.day !in startIso..endIso) continue
                m.restingHr?.takeIf { it > 0 }?.let { rhr[m.day] = it.toDouble() }
                m.avgHrv?.takeIf { it.isFinite() && it > 0.0 }?.let { hrv[m.day] = it }
                summaries[m.day] = daySummaryOf(m)
            }
            return Triple(rhr, hrv, summaries)
        }
        val device = (context as? NoopApplication)?.activeDeviceId.orEmpty()
        val rows = runCatching { CoreDailyRows.rows(startIso, endIso, device) }.getOrNull().orEmpty()
        for (row in rows) {
            row.restingHr?.takeIf { it > 0 }?.let { rhr[row.day] = it.toDouble() }
            row.avgHrv?.takeIf { it.isFinite() && it > 0.0 }?.let { hrv[row.day] = it }
            summaries[row.day] = daySummaryOf(row)
        }
        if (rhr.isEmpty() && hrv.isEmpty()) {
            runCatching { CoreRead.series(CoreRead.Metric.RestingHr, startIso, endIso) }.getOrNull().orEmpty()
                .forEach { pt -> if (pt.value.isFinite() && pt.value > 0) rhr[pt.day] = pt.value }
            runCatching { CoreRead.series(CoreRead.Metric.Hrv, startIso, endIso) }.getOrNull().orEmpty()
                .forEach { pt -> if (pt.value.isFinite() && pt.value > 0) hrv[pt.day] = pt.value }
        }
        return Triple(rhr, hrv, summaries)
    }

    private fun readWorkoutsInWindow(startSec: Long, endSec: Long, isSample: Boolean, sample: JournalSampleSource?): List<PkWorkoutSummaryRaw> {
        val rows = if (isSample && sample != null) {
            sample.workoutsInRange(startSec, endSec)
        } else {
            runCatching { CoreWorkoutRows.rows(30, emptyList()) }.getOrNull().orEmpty()
                .filter { it.startTs in startSec..endSec }
        }
        return rows.map { w ->
            PkWorkoutSummaryRaw(
                id = "${w.deviceId}:${w.source}:${w.startTs}",
                sport = w.sport,
                startEpochSec = w.startTs,
                endEpochSec = w.endTs,
                strain = w.strain,
                avgHr = w.avgHr,
                maxHr = w.maxHr,
                record = w,
            )
        }
    }

    private fun readHeartRateWindow(startSec: Long, endSec: Long, isSample: Boolean, sample: JournalSampleSource?): List<Pair<Long, Double>> {
        if (isSample && sample != null) return sample.heartRateInRange(startSec, endSec)
        return runCatching { CoreRead.heartRate(startSec, endSec).map { it.ts to it.bpm } }.getOrDefault(emptyList())
    }

    private fun resolveLinkedBiomarkers(compounds: List<PkCompoundSpec>, panels: List<BiomarkerPanel>): Map<String, BiomarkerReading> {
        val out = linkedMapOf<String, BiomarkerReading>()
        val allReadings = panels.flatMap { it.readings }
        for (spec in compounds) {
            val key = (spec.model as? KineticModel.TissueStore)?.linkedBiomarkerKey ?: continue
            val targetNorm = key.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
            val match = allReadings.filter { r ->
                val kNorm = r.markerKey.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
                val nNorm = r.displayName.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
                kNorm == targetNorm || nNorm == targetNorm || nNorm.contains(targetNorm)
            }.maxByOrNull { it.date }
            if (match != null) out[spec.id] = match
        }
        return out
    }

    internal fun buildSingleDayContextTags(
        daySummary: DaySummaryMetrics?,
        nightSummary: DaySummaryMetrics?,
        metabolic: MetabolicDayLog?,
        dayDoses: List<DoseEvent>,
        lastMealEpochSec: Long?,
        bedtimeEpochSec: Long?,
    ): Set<String> {
        val tags = linkedSetOf<String>()
        val mealSec = lastMealEpochSec ?: metabolic?.lastMealEpochSec
        val bedSec = bedtimeEpochSec ?: metabolic?.bedtimeEpochSec
        if (mealSec != null && bedSec != null && bedSec - mealSec in 0L..(2L * 3_600L)) {
            tags.add(PkDayContextTag.LATE_MEAL)
        }
        if (metabolic?.confounders?.contains(ConfounderType.LATE_MEAL) == true) tags.add(PkDayContextTag.LATE_MEAL)
        if (dayDoses.any { it.compoundId.equals(ClinicalCatalog.ETHANOL.id, ignoreCase = true) } ||
            metabolic?.confounders?.contains(ConfounderType.ALCOHOL) == true
        ) {
            tags.add(PkDayContextTag.ALCOHOL)
        }
        val strain = daySummary?.dayStrain?.takeIf { it.isFinite() }
        if ((strain != null && strain >= 16.0) || metabolic?.confounders?.contains(ConfounderType.EXTREME_STRAIN) == true) {
            tags.add(PkDayContextTag.HIGH_STRAIN)
        }
        if (daySummary?.feverFlagged == true || nightSummary?.feverFlagged == true ||
            metabolic?.confounders?.contains(ConfounderType.FEVER) == true ||
            metabolic?.confounders?.contains(ConfounderType.ILLNESS) == true
        ) {
            tags.add(PkDayContextTag.SICK)
        }
        return tags
    }

    private fun buildWindowContextTags(
        startDay: LocalDate,
        endDay: LocalDate,
        doses: List<DoseEvent>,
        metabolicByIso: Map<String, MetabolicDayLog>,
        daySummaries: Map<String, DaySummaryMetrics>,
        zone: ZoneId,
    ): Map<String, Set<String>> {
        val dosesByIso = doses.groupBy { logicalDayOf(it.takenAtEpochSec, it.captureZoneOr(zone)).toString() }
        val out = linkedMapOf<String, Set<String>>()
        var cur = startDay
        while (!cur.isAfter(endDay)) {
            val iso = cur.toString()
            val meta = metabolicByIso[iso]
            val sum = daySummaries[iso]
            val tags = buildSingleDayContextTags(sum, sum, meta, dosesByIso[iso].orEmpty(), meta?.lastMealEpochSec, meta?.bedtimeEpochSec)
            if (tags.isNotEmpty()) out[iso] = tags
            cur = cur.plusDays(1)
        }
        return out
    }

    /**
     * The dashed `Projected if adherent` tail, from the core alone (`goose.substancesCore` `forecasts`): it plans each dose at
     * the step it will be in, so a step whose doses are not logged is not passed by date. Null when it draws none.
     */
    internal suspend fun adherentForecast(
        compound: PkCompoundSpec,
        schedule: DoseSchedule,
        asOfEpochSec: Long,
        zone: ZoneId,
        doses: List<com.noop.biohack.pk.PkDoseInput>,
        customCompounds: List<PkCompoundSpec> = emptyList(),
        overrides: List<PkCompoundOverride> = emptyList(),
    ): PkForecastTail? {
        val kinetic = compound.model is KineticModel.Bateman1Comp || compound.model is KineticModel.BimodalRelease
        if (!kinetic || !CoreGoose.available || schedule.steps.any { it.doseQuantity.family != compound.unitFamily }) return null
        val answer = CoreGoose.substancesCore(
            CoreGooseWire.SubstancesInputs(
                zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(asOfEpochSec)),
                riverStartEpochSec = asOfEpochSec,
                riverEndEpochSec = asOfEpochSec,
                nowEpochSec = asOfEpochSec,
                doses = doses.map { CoreGooseWire.DoseRecord.of(it) },
                schedules = listOf(CoreGooseWire.ScheduleRecord.of(schedule)),
                forecastDays = OVERLAY_FORECAST_DAYS,
                customCompounds = customCompounds,
                compoundOverrides = overrides.map { CoreGooseWire.CompoundOverride(it.compoundId, it.overrideHalfLifeHours, it.note) },
                compoundPlaces = CoreCompoundPlaces.current,
            ),
        )
        val plan = answer.forecasts.firstOrNull { it.scheduleId == schedule.id } ?: return null
        // The tail starts from what is on board now, so it is without the same doses.
        val leftOut = answer.onBoard.firstOrNull { it.compoundId == plan.compoundId }?.dosesLeftOut?.text
        if (plan.centralSamples.size < 2) return null
        val points = List(plan.centralSamples.size) { i ->
            val level = plan.centralSamples[i].toDouble()
            PkSamplePoint(plan.startEpochSec + i * plan.stepSec, level, level, isProjected = true)
        }
        return PkForecastTail(
            compoundId = compound.id,
            displayUnit = compound.defaultDose.unit,
            startEpochSec = plan.startEpochSec,
            endEpochSec = points.last().epochSec,
            points = points,
            plannedDoseEpochsSec = plan.plannedDoseEpochsSec,
            label = listOfNotNull(PkForecast.PROJECTED_ADHERENT_LABEL, leftOut).joinToString(". "),
        )
    }

    private fun sampleCurveAtEpoch(curve: PkCurveResult, epochSec: Long): Triple<Double, Double, Double>? = when (curve) {
        is PkCurveResult.SystemicMassCurve -> curve.points.minByOrNull { abs(it.epochSec - epochSec) }?.let {
            Triple(it.centralLowCanonical ?: it.centralCanonical, it.centralCanonical, it.centralHighCanonical ?: it.centralCanonical)
        }
        is PkCurveResult.EthanolBacCurve -> curve.points.minByOrNull { abs(it.epochSec - epochSec) }?.let {
            Triple(it.mmLowGdL ?: it.michaelisMentenGdL, it.michaelisMentenGdL, it.mmHighGdL ?: it.michaelisMentenGdL)
        }
        is PkCurveResult.PhaseEnvelopeCurve -> curve.points.minByOrNull { abs(it.epochSec - epochSec) }?.let {
            Triple(it.centralLowCanonical ?: it.centralCanonical, it.centralCanonical, it.centralHighCanonical ?: it.centralCanonical)
        }
        else -> null
    }

    private fun fallbackUnknownSpec(dose: DoseEvent): PkCompoundSpec = PkCompoundSpec(
        id = dose.compoundId.ifBlank { "unknown_compound" },
        name = dose.compoundName.ifBlank { dose.compoundId.ifBlank { "Logged Compound" } },
        category = PkCompoundCategory.CUSTOM,
        defaultRoute = dose.route,
        defaultFormulation = dose.formulation,
        unitFamily = dose.doseUnit.family,
        defaultDose = DoseQuantity(dose.doseAmount.coerceAtLeast(1.0), dose.doseUnit),
        model = KineticModel.HomeostaticIntake(
            absorptionWindowHours = null,
            refusalReason = "Unrecognized compound profile; logged for history without fabricating a decay curve.",
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.USER_CUSTOM,
            citation = "User-logged compound entry",
        ),
        qualitativeNotes = "",
    )
}
