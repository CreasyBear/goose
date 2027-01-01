package com.noop.ui.presenter

import com.noop.data.JournalFoodDay

import android.content.Context
import androidx.compose.runtime.Immutable
import com.noop.NoopApplication
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.CaffeineDoseProposal
import com.noop.biohack.DoseEvent
import com.noop.biohack.JournalProposal
import com.noop.biohack.MealTimingProposal
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkDoseActivityDetailSnapshot
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.PkPreset
import com.noop.biohack.PkStepMarker
import com.noop.biohack.levelUnitLabel
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkOverlapNote
import com.noop.core.CoreBiohack
import com.noop.core.CoreBodyContext
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseWire
import com.noop.core.DayKey
import com.noop.core.Float32Base64
import com.noop.core.runCatchingCancellable
import com.noop.data.DailyMetric
import com.noop.data.DoseDetailDto
import com.noop.data.EffectTone
import com.noop.data.JournalEntry
import com.noop.data.JournalReadNight
import com.noop.data.JournalSampleSource
import com.noop.data.DueDay
import com.noop.data.DueReads
import com.noop.data.JournalStore
import com.noop.data.WorkoutRow
import com.noop.data.buildSampleReadNight
import com.noop.corebridge.FoodAdapter
import com.noop.readmodel.DietPlanRequest
import com.noop.readmodel.DietPlanState
import com.noop.readmodel.FoodDayRequest
import com.noop.readmodel.FoodDayState
import com.noop.readmodel.MealActionRequest
import com.noop.readmodel.MealDetailRequest
import com.noop.readmodel.MealDetailState
import com.noop.ui.biohack.DoseImpactMetric
import com.noop.ui.biohack.DoseImpactTab
import com.noop.ui.biohack.DoseWriteState
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.biohack.PkCarriedEntry
import com.noop.ui.biohack.PkScheduledDoseSuggestion
import com.noop.ui.biohack.formatConsumerCompoundName
import com.noop.ui.biohack.pkDoseAmountText
import com.noop.ui.biohack.resolveCanonicalPkCompoundId
import com.noop.ui.biohack.doseDay
import com.noop.ui.designsystem.field.InterferometerKde
import com.noop.domain.logicalDayNow
import com.noop.ui.today.buildSampleFixture
import com.noop.ui.today.SampleDayFixture
import com.noop.data.GooseStoreGateway
import com.noop.ui.GooseTelemetryMath
import com.noop.biohack.PkTelemetrySource
import com.noop.domain.GooseSessionClocks
import com.noop.ui.today.SamplePkTelemetrySource
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import com.noop.ui.today.DueRows
import com.noop.ui.today.TodayCaffeineAtBed
import com.noop.ui.today.TodayCoreStream
import com.noop.ui.today.selectTodayCoreDoses
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs

/**
 * Immutable M3 UI models & presenter gateway backed strictly by [JournalStore] + [buildSampleFixture].
 * Zero direct SQLite or repository imports.
 */

/**
 * One compound's day on the Doses page: the deck's line and the chart's lane, both from the core's answer.
 *
 * Every series is in [unitLabel] (`mg`, `g/dL`, `%`) and starts at [startEpochSec], [stepSec] apart.
 * [centralSamples] is the river's central series, what is in circulation; [totalSamples] is the river's
 * **total-body** series, which is the same quantity plus what has not been absorbed yet, and never an uncertainty
 * band (a Kotlin curve's high bound is what this field used to carry on the branches the core now answers).
 * [normalizedSamples] divides the central series by [peakCanonical], the river's own peak.
 *
 * A compound the core answered for without drawing a river - a programme with no dose yet, a dose logged with an
 * unrecorded amount, a peak under the river floor - carries empty series and a zero peak, so a reader that divides
 * by the peak guards it.
 */
@Immutable
internal data class DosesCurveSeries(
    val compoundId: String,
    val label: String,
    val unitLabel: String,
    val peakCanonical: Double,
    val activeNowCanonical: Double,
    val remainingOneHourFraction: Float,
    val halfLifeHours: Double?,
    val startEpochSec: Long,
    val stepSec: Long,
    val normalizedSamples: List<Float>,
    val centralSamples: List<Float>,
    val totalSamples: List<Float>,
)

@Immutable
internal data class DosesUiModel(
    val loading: Boolean = true,
    val selectedDate: LocalDate,
    val isToday: Boolean = true,
    val isSample: Boolean = false,
    val activeTab: GoosePkTab = GoosePkTab.BODY_LOAD_24H,
    val snapshot24h: Pk24hSnapshot? = null,
    val coreSubstances: CoreGooseWire.CoreSubstancesSnapshot? = null,
    val tracks: List<DosesCurveSeries> = emptyList(),
    val todayDoses: List<DoseEvent> = emptyList(),
    val carriedEntries: List<PkCarriedEntry> = emptyList(),
    /** The day's open slots, as rows. */
    val scheduledSuggestions: List<PkScheduledDoseSuggestion> = emptyList(),
    /** The core's due list and the step each schedule is in; null when it could not be read. */
    val due: DueDay? = null,
    val dueReadFailed: Boolean = false,
    val lowSupplyItems: List<PkInventoryItem> = emptyList(),
    val linkedBiomarkers: Map<String, BiomarkerReading> = emptyMap(),
    val allDoses: List<DoseEvent> = emptyList(),
    val presets: List<PkPreset> = emptyList(),
    val inventory: List<PkInventoryItem> = emptyList(),
    val overlapNotes: List<PkOverlapNote> = emptyList(),
    val lastMealEpochSec: Long? = null,
    val mealEpochsSec: List<Long> = emptyList(),
    /**
     * The day's one bed clock: the bedtime the Core resolved for it - what the headline prints and the chart marks -
     * and, with no Core answer, the same fallback the headline's own Kotlin branch uses. Never last night's measured
     * sleep onset, which is a different instant (yesterday evening) and would put a second bed clock on one page.
     */
    val bedtimeEpochSec: Long? = null,
    val nowEpochSec: Long = 0L,
    val overlaySnapshot: PkOverlaySnapshot? = null,
    val coreOverlay: CoreBiohack.OverlayItem? = null,
    val overlayDayContextTags: Map<String, Set<String>> = emptyMap(),
    val overlayStepMarkers: List<PkStepMarker> = emptyList(),
    /** Core's live journal answers (due stacks with sites, scored lots, programs, rollups, adherence calendar). */
    val journalCore: com.noop.data.JournalCoreBundle = com.noop.data.JournalCoreBundle(),
    /**
     * What Today knows of this day: its own Core answer (`goose.todayCore`, read with the arguments Today sends: the
     * caffeine still on board at bed, the bedtime it was solved at, each compound's 512-sample day stream), or, where
     * Today has none (Sample Mode, no native core), Today's Kotlin fallback for the caffeine at bed and the bedtime,
     * with no day streams. The Doses headline prints the number Today's on-board line prints from it.
     */
    val todayCore: JournalPage.DayCore? = null,
    /** The instant the levels are for on a day that is over (its bedtime); null for today, which reads now. */
    val levelAtEpochSec: Long? = null,
)

@Immutable
internal data class DoseDetailUiModel(
    val loading: Boolean = true,
    val unavailableDoseId: String? = null,
    val failed: Boolean = false,
    val stale: Boolean = false,
    val snapshot: PkDoseActivityDetailSnapshot? = null,
    val partialDose: DoseEvent? = null,
    val partialNotes: List<DoseSessionNote> = emptyList(),
    val allCompounds: List<PkCompoundSpec> = emptyList(),
    val overrides: Map<String, PkCompoundOverride> = emptyMap(),
    val savedPresets: List<PkPreset> = emptyList(),
    val inventoryByCompoundId: Map<String, PkInventoryItem> = emptyMap(),
    val measuredSleepHrSeries: List<Pair<Long, Double>> = emptyList(),
    val rhrNadirEpochSec: Long? = null,
    val nightLowestBpm: Double? = null,
    val impactTabs: List<DoseImpactTab> = emptyList(),
    val coreDoseDetail: CoreBiohack.DoseDetailResponse? = null,
    val vialInventory: PkInventoryItem? = null,
    val vialCapacityAmount: Double? = null,
    val activeSchedule: DoseSchedule? = null,
    val nightRhrDeltaBpm: Double? = null,
    val nightRhrSparkline: List<Float?> = emptyList(),
    val overlapNotes: List<PkOverlapNote> = emptyList(),
    val sevenDayBaselineNights: Int = 0,
    val sevenDayBaselineHrv: Double? = null,
    val sevenDayBaselineRhr: Double? = null,
    val sevenDayBaselineSleepMin: Double? = null,
    val sevenDayBaselineDeepMin: Double? = null,
    val writeState: DoseWriteState = DoseWriteState.Ready,
    val revision: Int = 0,
    val recentDoses: List<DoseEvent> = emptyList(),
    val levelAtEpochSec: Long? = null,
    val levelCanonical: Double? = null,
    val levelLeftOut: String? = null,
)

internal object JournalPresenter {

    fun sampleSourceOrNull(context: Context, anchorDate: LocalDate, zone: ZoneId): JournalSampleSource? {
        val session = NoopApplication.writerAdmissionOrNull(context)?.sampleSession?.value?.takeIf { it.active } ?: return null
        return FixtureSampleSource(buildSampleFixture(anchorDate, zone, session), session.sessionGeneration)
    }

    suspend fun loadDosesDay(
        context: Context,
        day: LocalDate,
        zone: ZoneId,
        activeTab: GoosePkTab,
    ): DosesUiModel {
        val sample = sampleSourceOrNull(context, day, zone)
        val data = JournalStore.loadDosesDay(context, day, zone, sample)
        val snap = data.snapshot24h
        val tracks = buildTracks(
            core = data.coreSubstances,
            compounds = snap.allCompounds,
            nowEpochSec = data.levelAtEpochSec ?: data.nowEpochSec,
            windowStartEpochSec = snap.windowStartEpochSec,
        )
        // By the day each dose was taken on where it was taken, as its detail says, not by where the phone is now.
        val sortedToday = (data.allDoses + snap.todayDoses).distinctBy { it.id }
            .filter { doseDay(it, zone) == day }.sortedBy { it.takenAtEpochSec }
        val listedIds = sortedToday.map { it.id }.toSet()
        val carried = buildPkCarriedEntriesFromTracks(snap, tracks, zone).filter { it.dose.id !in listedIds }
        val due = runCatchingCancellable {
            if (sample != null) DueRows.sample(sample.biohackStore, snap.allCompounds, data.nowEpochSec, zone)
            else DueReads.load(context, snap.allCompounds, data.nowEpochSec, zone)
        }.getOrNull()
        val scheduled = due?.let { DueRows.suggestions(it, snap.activeSchedules, zone) }.orEmpty()
        val isToday = day == com.noop.domain.logicalDay(java.time.Instant.ofEpochSecond(data.nowEpochSec), zone)
        // What Today knows of this day, read only for the page that prints it (`Now`): Calendar, 30/90 and Library
        // loads never show the headline, so they never pay for it.
        val todayCore = if (activeTab != GoosePkTab.BODY_LOAD_24H) null else withContext(Dispatchers.IO) {
            // Today's own inputs (`loadTodaySecondaryEnrichments`) are this day's snapshot: since the Doses day runs
            // on the one loader, `data.snapshot24h` is the snapshot this block used to build a second time, over the
            // same store, the same day and the same per-compound lookback (P2-16).
            val nowSec = data.nowEpochSec
            val pk = snap
            // Today's Core read: `selectTodayCoreDoses`, then `TodayCoreStream.load` with Today's arguments. Two
            // blocking store reads (the ±48 h confirmation doses and the day's slot keys), one Core night read and one
            // `goose.todayCore` call. Today sends its twin ledger row as `archive`; Swift reads it only for the twin
            // (`TodaySnapshot.twin`), which Doses never prints, and that row needs Today's merged day, so it is not sent.
            // Sample Mode makes no Core call, as Today makes none.
            val core = if (sample != null || !CoreGoose.available) null else {
                val nadir = pk.nocturnalNadir
                val nadirStart = nadir.sleepStartEpochSec
                val nadirOffset = nadir.rhrNadirOffsetHours
                // Today's main night (`loadDayTimelineSnapshot`): the core's night of the day.
                val mainNight = runCatchingCancellable { GooseStoreGateway.readNightOfDayBlocking(day.toString())?.night }.getOrNull()
                runCatchingCancellable {
                    val sent = selectTodayCoreDoses(
                        pk = pk,
                        store = GooseStoreGateway.biohackStoreBlocking(context, "today's doses") ?: return@runCatchingCancellable null,
                        day = day,
                        zone = zone,
                        referenceEpochSec = if (isToday) nowSec else null,
                    )
                    TodayCoreStream.load(
                        day = day,
                        nowEpochSec = nowSec,
                        plannedBedtimeEpochSec = pk.plannedBedtimeEpochSec,
                        doses = sent.river,
                        externalRefIds = sent.externalRefIds,
                        mealEpochsSec = pk.mealEpochsSec,
                        schedules = pk.activeSchedules,
                        mainNight = mainNight,
                        nadirEpochSec = if (nadirStart != null && nadirOffset != null) nadirStart + (nadirOffset * 3_600.0).toLong() else null,
                        zone = zone,
                        confirmations = sent.confirmations,
                        compoundOverrides = pk.overrides.values.toList(),
                        // The same body the day's own snapshot was built on, as Today sends.
                        body = CoreBodyContext.Body.of(pk.bodyContext),
                    )
                }.getOrNull()?.let { TodayCoreStream.accepted(it, day) }
            }
            // Which number reaches the headline, and from where, is one decision for both doors
            // (`TodayCaffeineAtBed`): the Core's answer for this day, or the same Kotlin fallback Today's own dial
            // prints from, over the same doses, meals, bedtime and caffeine spec.
            TodayCaffeineAtBed.forDay(day, zone, pk, core, isSample = sample != null)?.let(JournalSources::dayCore)
        }
        return DosesUiModel(
            loading = false,
            selectedDate = day,
            isToday = isToday,
            isSample = sample != null,
            activeTab = activeTab,
            snapshot24h = snap,
            coreSubstances = data.coreSubstances,
            tracks = tracks,
            todayDoses = sortedToday,
            carriedEntries = carried,
            scheduledSuggestions = scheduled,
            due = due,
            dueReadFailed = due == null,
            lowSupplyItems = data.inventory.filter { it.isLowSupply },
            linkedBiomarkers = data.linkedBiomarkers,
            allDoses = data.allDoses,
            presets = data.presets,
            inventory = data.inventory,
            overlapNotes = data.overlapNotes,
            lastMealEpochSec = snap.nocturnalNadir.lastMealEpochSec,
            // Those of the day: the snapshot has the ones of the days before it too, for its levels.
            mealEpochsSec = snap.mealEpochsSec.filter { it in snap.windowStartEpochSec..snap.windowEndEpochSec },
            // One bed clock a page (the chart's `Bed`, the headline's, the card's wash and the levels under it): the
            // day core's bedtime, else the fallback `TodayCaffeineAtBed.forDay` would have used for the headline.
            bedtimeEpochSec = todayCore?.bedtimeEpochSec
                ?: BiologicalDayWindow.of(day, zone).resolveBedtime(snap.plannedBedtimeEpochSec, zone),
            nowEpochSec = data.nowEpochSec,
            journalCore = data.journalCore,
            todayCore = todayCore,
            levelAtEpochSec = data.levelAtEpochSec,
        )
    }

    suspend fun loadCalendarDoses(
        context: Context,
        month: YearMonth,
        anchorDate: LocalDate,
        zone: ZoneId,
    ): List<DoseEvent> = JournalStore.loadCalendarDoses(context, month, zone, sampleSourceOrNull(context, anchorDate, zone))

    suspend fun loadDosesOverlay(
        context: Context,
        compoundId: String,
        endDay: LocalDate,
        windowDays: Int,
        includeForecast: Boolean,
        zone: ZoneId,
    ): JournalStore.DosesOverlayData = JournalStore.loadDosesOverlay(
        context = context,
        compoundId = compoundId,
        endDay = endDay,
        windowDays = windowDays,
        includeForecast = includeForecast,
        zone = zone,
        sample = sampleSourceOrNull(context, endDay, zone),
    )

    suspend fun loadDoseDetail(
        context: Context,
        doseId: String,
        day: LocalDate,
        zone: ZoneId,
        revision: Int,
    ): DoseDetailUiModel {
        val sample = sampleSourceOrNull(context, day, zone)
        val data = JournalStore.loadDoseDetail(context, doseId, day, zone, sample)
        val snap = data.snapshot
        if (snap == null) {
            return DoseDetailUiModel(
                loading = false,
                unavailableDoseId = doseId,
                allCompounds = data.allCompounds,
                overrides = data.overrides,
                savedPresets = data.savedPresets,
                inventoryByCompoundId = data.inventoryByCompoundId,
                revision = revision,
            )
        }
        val impactTabs = buildImpactTabs(
            data.coreDoseDetail?.nights.orEmpty(), data.coreDoseDetail?.analysis, data.coreDoseDetail?.analysisDto,
            data.coreDoseDetail?.nightCounts.orEmpty(),
        )
        return DoseDetailUiModel(
            loading = false,
            snapshot = snap,
            allCompounds = data.allCompounds,
            overrides = data.overrides,
            savedPresets = data.savedPresets,
            inventoryByCompoundId = data.inventoryByCompoundId,
            measuredSleepHrSeries = data.measuredSleepHrSeries,
            rhrNadirEpochSec = data.rhrNadirEpochSec,
            nightLowestBpm = data.nightLowestBpm,
            impactTabs = impactTabs,
            coreDoseDetail = data.coreDoseDetail,
            levelLeftOut = data.levelLeftOut,
            vialInventory = data.vialInventory,
            vialCapacityAmount = data.vialCapacityAmount,
            activeSchedule = data.activeSchedule,
            nightRhrDeltaBpm = data.nightRhrDeltaBpm,
            nightRhrSparkline = data.nightRhrSparkline,
            overlapNotes = data.overlapNotes,
            sevenDayBaselineNights = data.sevenDayBaselineNights,
            sevenDayBaselineHrv = data.sevenDayBaselineHrv,
            sevenDayBaselineRhr = data.sevenDayBaselineRhr,
            sevenDayBaselineSleepMin = data.sevenDayBaselineSleepMin,
            sevenDayBaselineDeepMin = data.sevenDayBaselineDeepMin,
            revision = revision,
            recentDoses = data.recentDoses,
            levelAtEpochSec = data.levelAtEpochSec,
            levelCanonical = data.levelCanonical,
        )
    }

    suspend fun loadStackDetail(
        context: Context,
        stackId: String,
        zone: ZoneId,
    ): JournalStore.StackDetailData? =
        JournalStore.loadStackDetail(context, stackId, zone, sampleSourceOrNull(context, logicalDayNow(zone), zone))

    suspend fun loadFoodDayState(
        context: Context,
        dayKey: String,
        zone: ZoneId,
        generation: Long = FoodAdapter.hostGenerationProvider?.invoke() ?: 0L,
        sourceRevision: Long = FoodAdapter.currentRevision(),
    ): FoodDayState {
        val reading = GooseSessionClocks.current().capture(zone)
        val activeDate = DayKey.parseOrNull(dayKey) ?: reading.logicalDay
        val window = BiologicalDayWindow.of(activeDate, zone)
        val fixture = sampleSourceOrNull(context, activeDate, zone)
        val isSample = fixture != null || com.noop.sample.inSample()
        if (fixture != null) {
            com.noop.projectSampleFoodDay(fixture.foodDay(dayKey), dayKey, zone, generation, sourceRevision)?.let { return it }
        } else {
            val projection = com.noop.withFoodEnergyProfile(context) { profile ->
                FoodAdapter.foodDay(
                    FoodDayRequest(
                        generation = generation,
                        sessionId = if (isSample) "sample" else "live",
                        sourceRevision = sourceRevision,
                        nowSec = reading.epochSec,
                        dayISO = activeDate.toString(),
                        zoneID = zone.id,
                        fromSec = window.startEpochSec,
                        throughSec = window.endEpochSec,
                        bedtimeSec = com.noop.foodBedtimeSec(context, activeDate, zone),
                    ),
                    profile,
                ).getOrNull()
            }
            if (projection != null) return com.noop.presentFoodDay(projection)
        }

        return FoodDayState(
            generation = generation,
            sourceRevision = sourceRevision,
            dayISO = activeDate.toString(),
            zoneID = zone.id,
            source = if (isSample) "sample" else "unavailable",
            missingReasons = listOf("unavailable"),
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
    }

    suspend fun loadDietPlanState(
        context: Context,
        dayKey: String,
        zone: ZoneId,
        generation: Long = FoodAdapter.hostGenerationProvider?.invoke() ?: 0L,
        sourceRevision: Long = FoodAdapter.currentRevision(),
    ): DietPlanState {
        val reading = GooseSessionClocks.current().capture(zone)
        val activeDate = DayKey.parseOrNull(dayKey) ?: reading.logicalDay
        val isSample = sampleSourceOrNull(context, activeDate, zone) != null
        val sessionId = if (isSample) "sample" else "live"
        val projection = FoodAdapter.dietPlan(
            DietPlanRequest(
                generation = generation,
                sessionId = sessionId,
                sourceRevision = sourceRevision,
                nowSec = reading.epochSec,
                dayISO = activeDate.toString(),
                zoneID = zone.id,
                personId = "wearer",
                planRevision = sourceRevision,
                burnBasis = "core",
                trainingDays = emptyList(),
            ),
        ).getOrNull()

        return if (projection != null) {
            DietPlanState(
                generation = projection.generation,
                sourceRevision = projection.sourceRevision,
                dayISO = projection.dayISO,
                zoneID = projection.zoneID,
                source = projection.source,
                missingReasons = projection.missingReasons,
                revision = projection.revision,
                targetKcal = projection.targetKcal,
                changePending = projection.changePending,
                advice = projection.advice,
                trainingGoals = projection.trainingGoals,
                weighInsKg = projection.weighInsKg,
                weeklyChangeKg = projection.weeklyChangeKg,
            )
        } else {
            DietPlanState(
                generation = generation,
                sourceRevision = sourceRevision,
                dayISO = activeDate.toString(),
                zoneID = zone.id,
                source = if (isSample) "sample" else "unavailable",
                missingReasons = listOf("unavailable"),
                revision = sourceRevision,
                targetKcal = null,
                changePending = false,
                advice = emptyList(),
                trainingGoals = emptyList(),
                weighInsKg = emptyList(),
                weeklyChangeKg = null,
            )
        }
    }

    suspend fun loadMealDetailState(
        request: MealDetailRequest,
    ): MealDetailState {
        val projection = FoodAdapter.mealDetail(request).getOrNull()
        return if (projection != null) {
            MealDetailState(
                generation = projection.generation,
                sourceRevision = projection.sourceRevision,
                dayISO = projection.dayISO,
                zoneID = projection.zoneID,
                source = projection.source,
                missingReasons = projection.missingReasons,
                mealId = projection.mealId,
                title = projection.title,
                kcal = projection.kcal,
                proteinG = projection.proteinG,
                entryIds = projection.entryIds,
                historyIds = projection.historyIds,
                channels = projection.channels,
                capabilities = projection.capabilities,
            )
        } else {
            MealDetailState(
                generation = request.generation,
                sourceRevision = request.sourceRevision,
                dayISO = request.dayISO,
                zoneID = request.zoneID,
                source = "unavailable",
                missingReasons = listOf("unavailable"),
                mealId = request.mealId,
                title = "",
                kcal = null,
                proteinG = null,
                entryIds = emptyList(),
                historyIds = emptyList(),
                channels = emptyList(),
                capabilities = emptyList(),
            )
        }
    }

    suspend fun executeMealAction(request: MealActionRequest) =
        FoodAdapter.applyMealAction(request)

    // ---- Internal Pure Helpers ----

    /**
     * The day's tracks, from the core's answer only.
     *
     * Every number a track carries is the Swift engine's: the samples and the peak from its river, the amount now,
     * the half-life and the hour fraction from its on-board row. A compound the core gives neither gets no track.
     *
     * No core answer means no tracks: the page draws its empty state rather than a second engine's curves.
     */
    private fun buildTracks(
        core: CoreGooseWire.CoreSubstancesSnapshot?,
        compounds: List<PkCompoundSpec>,
        nowEpochSec: Long,
        windowStartEpochSec: Long,
    ): List<DosesCurveSeries> {
        if (core == null) return emptyList()
        val specsById = compounds.associateBy { it.id }
        val riverById = core.rivers.associateBy { it.compoundId }
        val onBoardById = core.onBoard.associateBy { it.compoundId }
        val out = mutableListOf<DosesCurveSeries>()

        // Rivers first, in the core's own order, then any compound it says is on board without drawing a river for it
        // (its peak is under the river floor): the deck keeps the line, the chart draws no lane.
        for (cid in (core.rivers.map { it.compoundId } + core.onBoard.map { it.compoundId }).distinct()) {
            val spec = specsById[cid] ?: continue
            val river = riverById[cid]
            val onBoard = onBoardById[cid]
            val central = river?.centralSamples?.values?.toList().orEmpty()
            val total = river?.totalSamples?.values?.toList().orEmpty()
            val startSec = if (central.size >= 2) core.riverStartEpochSec else windowStartEpochSec
            val stepSec = if (central.size >= 2) {
                ((core.riverEndEpochSec - core.riverStartEpochSec) / (central.size - 1)).coerceAtLeast(60L)
            } else {
                900L
            }
            val peak = river?.peakCanonical ?: 0.0
            val activeNow = onBoard?.activeNowCanonical ?: 0.0
            out.add(
                DosesCurveSeries(
                    compoundId = cid,
                    label = formatConsumerCompoundName(cid, spec.name),
                    unitLabel = onBoard?.displayUnitLabel?.takeIf { it.isNotEmpty() } ?: spec.levelUnitLabel(),
                    peakCanonical = peak,
                    activeNowCanonical = activeNow,
                    // The engine's own answer where it gives one; `goose.substancesCore` does not carry it, so there
                    // the river is read an hour out, which is the same curve.
                    remainingOneHourFraction = onBoard?.fractionRemainingInOneHour?.toFloat()?.coerceIn(0f, 1f)
                        ?: oneHourFraction(central, startSec, stepSec, nowEpochSec, activeNow),
                    halfLifeHours = onBoard?.halfLifeHours ?: spec.halfLifeHours,
                    startEpochSec = startSec,
                    stepSec = stepSec,
                    normalizedSamples = if (peak > 0.0) central.map { (it / peak.toFloat()).coerceIn(0f, 1f) } else emptyList(),
                    centralSamples = central,
                    totalSamples = total,
                ),
            )
        }

        return out
    }

    /** What is left an hour from now as a fraction of the level now, read off the core's own river. */
    private fun oneHourFraction(
        central: List<Float>,
        startSec: Long,
        stepSec: Long,
        nowEpochSec: Long,
        activeNowCanonical: Double,
    ): Float {
        if (central.isEmpty()) return 0f
        val atNow = if (activeNowCanonical > 1e-6) activeNowCanonical else sampleValueAt(central, startSec, stepSec, nowEpochSec)
        if (atNow <= 1e-6) return 0f
        val atHour = sampleValueAt(central, startSec, stepSec, nowEpochSec + 3_600L)
        return (atHour / atNow).toFloat().coerceIn(0f, 1f)
    }

    private fun sampleValueAt(samples: List<Float>, startSec: Long, stepSec: Long, epochSec: Long): Double {
        if (samples.isEmpty()) return 0.0
        val idx = ((epochSec - startSec).toDouble() / stepSec.toDouble()).coerceIn(0.0, samples.lastIndex.toDouble())
        val lo = idx.toInt().coerceIn(0, samples.lastIndex)
        val hi = minOf(lo + 1, samples.lastIndex)
        val frac = idx - lo
        return samples[lo] + (samples[hi] - samples[lo]) * frac
    }

    private fun buildPkCarriedEntriesFromTracks(
        snap: Pk24hSnapshot,
        tracks: List<DosesCurveSeries>,
        zone: ZoneId,
    ): List<PkCarriedEntry> {
        val todayIds = snap.todayDoses.map { it.id }.toSet()
        val specsById = snap.allCompounds.associateBy { it.id }
        // On board counts as well as drawn: a compound whose whole-day peak is under the core's river floor has no
        // river and so no peak, but the core still says how much of it is in the wearer now, and the dose that put
        // it there is exactly what this row names. Before the deck read the core's answer, the Kotlin curve gave
        // every such compound a peak and the row came with it.
        val activeCompoundIds = tracks
            .filter { it.peakCanonical > 1e-4 || it.activeNowCanonical > 1e-4 }
            .map { it.compoundId }
            .toSet()
        return snap.lookbackDoses
            .asSequence()
            .filter { it.id !in todayIds && it.takenAtEpochSec < snap.windowStartEpochSec }
            .filter { dose ->
                val cid = resolveCanonicalPkCompoundId(dose.compoundId, snap.allCompounds) ?: dose.compoundId
                cid in activeCompoundIds
            }
            .groupBy { dose -> resolveCanonicalPkCompoundId(dose.compoundId, snap.allCompounds) ?: dose.compoundId }
            .values
            .mapNotNull { doses ->
                val latest = doses.maxByOrNull { it.takenAtEpochSec } ?: return@mapNotNull null
                val cid = resolveCanonicalPkCompoundId(latest.compoundId, snap.allCompounds) ?: latest.compoundId
                val spec = specsById[cid]
                val shotDay = JournalStore.logicalDayOf(latest.takenAtEpochSec, latest.captureZoneOr(zone))
                val daysAgo = (snap.day.toEpochDay() - shotDay.toEpochDay()).toInt().coerceAtLeast(1)
                PkCarriedEntry(
                    dose = latest,
                    name = formatConsumerCompoundName(cid, spec?.name ?: latest.compoundName),
                    amount = pkDoseAmountText(latest),
                    subtitle = if (daysAgo == 1) "From yesterday" else "From $daysAgo days ago",
                    shotDay = shotDay,
                )
            }
            .sortedByDescending { it.dose.takenAtEpochSec }
    }

    internal fun buildImpactTabs(
        nights: List<CoreBiohack.DosePageNight>,
        core: CoreGooseWire.CoreDoseDetailSnapshot?,
        coreDto: DoseDetailDto? = null,
        nightCounts: List<CoreBiohack.NightCount> = emptyList(),
    ): List<DoseImpactTab> {
        fun counts(metric: DoseImpactMetric) = nightCounts.firstOrNull { it.metricKey == metric.name }
        // The dots are the core's nights: the phone picks none.
        fun dots(metric: DoseImpactMetric, kind: String) =
            nights.filter { it.kind == kind }.mapNotNull { it.values[metric.name]?.toFloat() }.toFloatArray()
        if (coreDto != null && coreDto.tabs.isNotEmpty()) {
            val mapped = coreDto.tabs.mapNotNull { t ->
                val metric = DoseImpactMetric.entries.firstOrNull { it.name == t.metricKey } ?: return@mapNotNull null
                val withArr = dots(metric, "with")
                val withoutArr = dots(metric, "without")
                val kde = if (t.metricKey == coreDto.tabs.first().metricKey && coreDto.kde != null) {
                    InterferometerKde(Float32Base64.decode(coreDto.kde.grid), Float32Base64.decode(coreDto.kde.densityWith), Float32Base64.decode(coreDto.kde.densityWithout))
                } else null
                DoseImpactTab(
                    metric = metric,
                    withSamples = withArr,
                    withoutSamples = withoutArr,
                    adjusted = com.noop.biohack.AdjustedInterferometerEffect(
                        welch = com.noop.biohack.WelchEffectSummary(t.meanWith.toFloat(), t.meanWithout.toFloat(), t.meanDiff.toFloat(), Float.NaN, Float.NaN, t.nWith, t.nWithout, t.tone.toEffectTone()),
                        lag1Rho = t.lag1Rho.toFloat(), ar1Vif = t.ar1Vif.toFloat(), adjustedCiLow = t.adjustedCiLow.toFloat(), adjustedCiHigh = t.adjustedCiHigh.toFloat(),
                        rawTwoSidedP = t.rawP ?: Double.NaN, holmAdjustedP = t.holmP ?: Double.NaN, isPowered = t.powered, tone = t.tone.toEffectTone(),
                    ),
                    kde = kde,
                    gaps = counts(metric)?.gaps,
                    leftOut = counts(metric)?.leftOut,
                )
            }
            if (mapped.isNotEmpty()) return mapped
        }
        if (core != null && core.tabs.isNotEmpty()) {
            val mapped = core.tabs.mapNotNull { t ->
                val metric = DoseImpactMetric.entries.firstOrNull { it.name == t.metricKey } ?: return@mapNotNull null
                val withArr = dots(metric, "with")
                val withoutArr = dots(metric, "without")
                val kde = if (t.metricKey == core.tabs.first().metricKey &&
                    core.kdeGrid != null && core.kdeWith != null && core.kdeWithout != null
                ) {
                    InterferometerKde(core.kdeGrid.values, core.kdeWith.values, core.kdeWithout.values)
                } else null
                DoseImpactTab(
                    metric = metric,
                    withSamples = withArr,
                    withoutSamples = withoutArr,
                    adjusted = com.noop.biohack.AdjustedInterferometerEffect(
                        welch = com.noop.biohack.WelchEffectSummary(
                            meanWith = t.meanWith, meanWithout = t.meanWithout, meanDiff = t.meanDiff,
                            ciLow = Float.NaN, ciHigh = Float.NaN, nWith = t.nWith, nWithout = t.nWithout,
                            tone = t.tone.toEffectTone(),
                        ),
                        lag1Rho = t.lag1Rho,
                        ar1Vif = t.ar1Vif,
                        adjustedCiLow = t.adjustedCiLow,
                        adjustedCiHigh = t.adjustedCiHigh,
                        rawTwoSidedP = t.rawP ?: Double.NaN,
                        holmAdjustedP = t.holmP ?: Double.NaN,
                        isPowered = t.powered,
                        tone = t.tone.toEffectTone(),
                    ),
                    kde = kde,
                    gaps = counts(metric)?.gaps,
                    leftOut = counts(metric)?.leftOut,
                )
            }
            if (mapped.isNotEmpty()) return mapped
        }
        // No answer from the core: no statistics. The phone works none out.
        return emptyList()
    }

    private fun CoreGooseWire.Tone.toEffectTone() = when (this) {
        CoreGooseWire.Tone.NEUTRAL_SILVER -> com.noop.biohack.EffectSignalTone.NEUTRAL_SILVER
        CoreGooseWire.Tone.FAVORABLE_EMERALD -> com.noop.biohack.EffectSignalTone.FAVORABLE_EMERALD
        CoreGooseWire.Tone.UNFAVORABLE_AMBER -> com.noop.biohack.EffectSignalTone.UNFAVORABLE_AMBER
    }

    private fun EffectTone.toEffectTone() = when (this) {
        EffectTone.NEUTRAL_SILVER -> com.noop.biohack.EffectSignalTone.NEUTRAL_SILVER
        EffectTone.FAVORABLE_EMERALD -> com.noop.biohack.EffectSignalTone.FAVORABLE_EMERALD
        EffectTone.UNFAVORABLE_AMBER -> com.noop.biohack.EffectSignalTone.UNFAVORABLE_AMBER
    }

    private class FixtureSampleSource(
        private val fixture: SampleDayFixture,
        override val sessionGeneration: Long,
    ) : JournalSampleSource {
        override val biohackStore: BiohackStore get() = fixture.biohackStore
        override val selectedDate: LocalDate get() = fixture.anchorDate
        override fun pkTelemetry(): PkTelemetrySource = SamplePkTelemetrySource(fixture)
        override fun foodDay(dayIso: String): JournalFoodDay? = fixture.dayForIso(dayIso)?.foodDay
        override fun allFoodDays(): List<JournalFoodDay> = fixture.days.map { it.foodDay }
        override fun dailyMetrics(): List<DailyMetric> = fixture.dailyMetrics
        override fun heartRateInRange(startSec: Long, endSec: Long): List<Pair<Long, Double>> = fixture.heartRateInRange(startSec, endSec)
        override fun sleepNight(day: LocalDate): JournalReadNight? = fixture.dayFor(day)?.let {
            buildSampleReadNight(
                it.sleepStartSec, it.sleepEndSec, it.efficiency, it.restingHr, it.hrv,
                it.sleepStages.map { st -> Triple(st.stage, st.startSec, st.endSec) },
            )
        }
        override fun nextSleepStartSec(day: LocalDate): Long? = fixture.dayFor(day.plusDays(1))?.sleepStartSec
        override fun mealEpochsForDays(dayKeys: List<String>): List<Long> = fixture.mealEpochsForDays(dayKeys)
        override fun workoutsInRange(startSec: Long, endSec: Long): List<WorkoutRow> = fixture.workoutsInRange(startSec, endSec)
    }
}
