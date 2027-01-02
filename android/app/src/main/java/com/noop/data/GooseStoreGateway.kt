package com.noop.data

import com.noop.domain.GooseSessionClocks
import android.content.Context
import com.noop.NoopApplication
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.BiohackStoreHandle
import com.noop.biohack.JournalDoor
import com.noop.biohack.JournalOutcome
import com.noop.biohack.JournalResult
import com.noop.biohack.JournalStep
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.stepDidNotWork
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreSleepEpochs
import com.noop.core.CoreSleepProvenance
import com.noop.core.CoreStress
import com.noop.core.runCatchingCancellable
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.RestTraitLookup
import com.noop.domain.GooseLogic
import com.noop.domain.readMergedJournal
import com.noop.prefs.NoopPrefs
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

typealias CoreDay = CoreRead.Day
typealias CoreNight = CoreRead.Night
typealias CoreNightStage = CoreRead.Night.Stage
typealias CoreHeartPoint = CoreRead.HeartPoint
typealias CoreNap = CoreRead.Nap
typealias CorePoint = CoreRead.Point
typealias CoreMetric = CoreRead.Metric
typealias CoreFoodDay = CoreFood.Day
typealias CoreFoodMeal = CoreFood.Meal
typealias CoreFoodEntry = CoreFood.Entry
typealias CoreFoodItem = CoreFood.Item
typealias CoreFoodHabit = CoreFood.Habit
typealias CoreFoodComboSuggestion = CoreFood.ComboSuggestion
typealias CoreStressDay = CoreStress.Day
typealias CoreEnergyPoint = CoreEnergyDetail.Point

internal const val CORE_TIME_SENSITIVE_DAY_TTL_MS: Long = CoreRead.TIME_SENSITIVE_DAY_TTL_MS

internal val TODAY_GATEWAY_BASELINE_METRICS: List<CoreMetric> = listOf(
    CoreMetric.Charge,
    CoreMetric.SleepMinutes,
    CoreMetric.Effort,
    CoreMetric.Hrv,
    CoreMetric.RestingHr,
    CoreMetric.RespRate,
)

@JvmInline
internal value class BaselinePercent(val value: Double)

@JvmInline
internal value class BaselineMinutes(val value: Double)

@JvmInline
internal value class BaselineStrain21(val value: Double)

@JvmInline
internal value class BaselineHrvMs(val value: Double)

@JvmInline
internal value class BaselineRestingHrBpm(val value: Double)

@JvmInline
internal value class BaselineRespRateRpm(val value: Double)

/**
 * Strongly typed 7-day baseline record preventing `%` ([CoreMetric.Rest]), `minutes` ([CoreMetric.SleepMinutes]),
 * and `0..21` strain ([CoreMetric.Effort]) from colliding silently in untyped `Map<CoreMetric, Double>`.
 */
internal data class TodayBaselines(
    val chargePct: BaselinePercent? = null,
    val sleepActualMin: BaselineMinutes? = null,
    val restPct: BaselinePercent? = null,
    val strain21: BaselineStrain21? = null,
    val hrvRmssdMs: BaselineHrvMs? = null,
    val restingHrBpm: BaselineRestingHrBpm? = null,
    val respRateRpm: BaselineRespRateRpm? = null,
) {
    val isEmpty: Boolean
        get() = chargePct == null &&
            sleepActualMin == null &&
            restPct == null &&
            strain21 == null &&
            hrvRmssdMs == null &&
            restingHrBpm == null &&
            respRateRpm == null

    fun isNotEmpty(): Boolean = !isEmpty

    fun toLegacyMap(): Map<CoreMetric, Double> = buildMap {
        chargePct?.let { put(CoreMetric.Charge, it.value) }
        sleepActualMin?.let { put(CoreMetric.SleepMinutes, it.value) }
        restPct?.let { put(CoreMetric.Rest, it.value) }
        strain21?.let { put(CoreMetric.Effort, it.value) }
        hrvRmssdMs?.let { put(CoreMetric.Hrv, it.value) }
        restingHrBpm?.let { put(CoreMetric.RestingHr, it.value) }
        respRateRpm?.let { put(CoreMetric.RespRate, it.value) }
    }

    companion object {
        fun fromLegacyMap(map: Map<CoreMetric, Double>): TodayBaselines = TodayBaselines(
            chargePct = map[CoreMetric.Charge]?.takeIf { it.isFinite() }?.let(::BaselinePercent),
            sleepActualMin = map[CoreMetric.SleepMinutes]?.takeIf { it.isFinite() }?.let(::BaselineMinutes),
            restPct = map[CoreMetric.Rest]?.takeIf { it.isFinite() }?.let(::BaselinePercent),
            strain21 = map[CoreMetric.Effort]?.takeIf { it.isFinite() }?.let(::BaselineStrain21),
            hrvRmssdMs = map[CoreMetric.Hrv]?.takeIf { it.isFinite() }?.let(::BaselineHrvMs),
            restingHrBpm = map[CoreMetric.RestingHr]?.takeIf { it.isFinite() }?.let(::BaselineRestingHrBpm),
            respRateRpm = map[CoreMetric.RespRate]?.takeIf { it.isFinite() }?.let(::BaselineRespRateRpm),
        )
    }
}

/**
 * Pure data-layer off-main I/O gateway for Core, BiohackStore, and WhoopRepository (`com.noop.data`).
 * Zero `com.noop.ui` imports so `non_ui_to_ui_imports = 0/0` and `com/noop/ui` never touches SQLite/Core directly.
 */
/**
 * How a UI file names the repository without holding it (Gate 1 P1-5).
 *
 * `AppViewModel.repoHandle` is the repository under another name, so a screen that called it had direct store access
 * however the ratchet spelled the check. The overloads below take this handle instead and open the repository inside
 * the data layer, which is the only place that may.
 */
internal fun interface GooseRepoHandle {
    fun repository(): WhoopRepository
}

/**
 * The sleep need a day measures its night against, and the night it was stored for: that day's own, else the newest of
 * the [CARRY_NIGHTS] nights before it ([carried]). Never an older need, a population need or a default.
 */
internal data class SleepNeed(val minutes: Double, val night: LocalDate, val carried: Boolean) {
    companion object {
        /** How many nights back a missing need may be carried from. Older than this, the day shows no need at all. */
        const val CARRY_NIGHTS = 3L

        /**
         * The need for [selectedDate] from the stored `sleep_need_min` [rows] (one per night): the row for
         * [selectedDate], else the newest row from `selectedDate − 3` to `selectedDate − 1`. Only a stored need above 0
         * counts, and never one stored for a night after [selectedDate]. Null when none qualifies.
         */
        fun pick(rows: List<MetricSeriesRow>, selectedDate: LocalDate): SleepNeed? {
            val earliest = selectedDate.minusDays(CARRY_NIGHTS)
            val held = rows.mapNotNull { row ->
                val night = runCatching { LocalDate.parse(row.day) }.getOrNull() ?: return@mapNotNull null
                val stored = row.value.takeIf { it.isFinite() && it > 0 } ?: return@mapNotNull null
                (night to stored).takeIf { !night.isBefore(earliest) && !night.isAfter(selectedDate) }
            }
            val (night, minutes) = held.lastOrNull { it.first == selectedDate } ?: held.maxByOrNull { it.first } ?: return null
            return SleepNeed(minutes, night, carried = night != selectedDate)
        }
    }
}

internal object GooseStoreGateway {

    /**
     * Hook populated by UI sample-session coordinator when sample sandbox is active so `biohackStoreBlocking`
     * and sample pond triplet queries remain non-UI inside `com.noop.data`.
     */
    @Volatile
    var sampleBioStoreProvider: ((Context, LocalDate?) -> BiohackStore)? = null

    @Volatile
    var samplePondSeriesTripletProvider: ((Context, String, String) -> Triple<List<CorePoint>, List<CorePoint>, List<CorePoint>>)? = null

    fun isSampleMode(context: Context): Boolean =
        NoopApplication.writerAdmissionOrNull(context)?.isSampleMode == true

    fun openCoreReadBlocking(context: Context) {
        if (isSampleMode(context)) return
        CoreRead.open(context)
    }

    suspend fun openCoreRead(context: Context) = withContext(Dispatchers.IO) {
        if (!isSampleMode(context)) CoreRead.open(context)
    }

    fun isLiveBioStoreInSampleMode(store: BiohackStore, ctx: Context?): Boolean {
        val ownerCtx = BiohackStoreProvider.liveOwnerContext(store) ?: ctx
        return ownerCtx != null && NoopApplication.writerAdmissionOrNull(ownerCtx)?.isSampleMode == true
    }

    fun biohackStoreHandle(store: BiohackStore): BiohackStoreHandle? =
        BiohackStoreProvider.handleOf(store)

    /** Why the dose journal does not open, or null. While it is there nothing else of the journal can be read or saved. */
    fun journalHoldFlow(): StateFlow<com.noop.core.CoreBiohack.JournalHoldWire?> = BiohackStoreProvider.journalHold

    fun restoredJournalFlow(): StateFlow<com.noop.core.CoreBiohack.JournalRestoreDone?> = BiohackStoreProvider.restoredWhileShut

    /** What this start has found out about the dose journal. Before it is known no page may draw. */
    fun journalStartFlow(): StateFlow<com.noop.biohack.JournalStart> = BiohackStoreProvider.journalStart

    /** One step on a way out of a journal that does not open. */
    internal suspend fun journalWayOut(context: Context, step: JournalStep): JournalOutcome {
        if (step !is JournalStep.Candidate) return BiohackStoreProvider.wayOut(context, step)
        // Check a blocking caller's thread lease before the provider dispatches to IO. Recovery
        // needs the process owner, never a mounted journal or a successful ordinary store read.
        val app = context.applicationContext as? NoopApplication
        if (app == null || app.isSampleProcess || app.isGoldenFixtureProcess || app.writerAdmission.isSampleMode ||
            app.writerAdmission.hasActiveAdmissionLease(kotlin.coroutines.coroutineContext)) {
            return JournalOutcome.Said(GooseFormatter.stepDidNotWork, isProblem = true)
        }
        return BiohackStoreProvider.wayOut(app, step)
    }

    /** The journals kept beside the one in use, for the Backup page. Null in the sample, and when the core gives no answer. */
    internal suspend fun keptJournals(context: Context): com.noop.core.CoreBiohack.KeptJournals? {
        if (isSampleMode(context)) return null
        val nowMs = GooseSessionClocks.current().nowMs()
        val zone = com.noop.core.CoreGooseWire.ZoneRecord.of(GooseSessionClocks.current().zone, java.time.Instant.ofEpochMilli(nowMs))
        return com.noop.core.runCatchingCancellable {
            com.noop.core.CoreBiohack.keptJournals(com.noop.core.CoreBiohack.defaultDbPath(context), zone, nowMs)
        }.getOrNull()
    }

    /**
     * The dose journal, or null while it does not open ([BiohackStoreProvider.openOrNull]). Null is the whole answer: a
     * page draws what it can without the journal, and the card ([journalHoldFlow]) says why. It never throws for a shut
     * journal, so no page dies on the main thread.
     */
    fun biohackStoreBlocking(context: Context, reader: String = "a page"): BiohackStore? =
        if (isSampleMode(context)) {
            checkNotNull(sampleBioStoreProvider) {
                "Sample BiohackStore provider not initialized"
            }.invoke(context, null)
        } else {
            BiohackStoreProvider.openOrNull(context, reader)
        }

    /**
     * The journal for a write the wearer is waiting on. It throws [com.noop.biohack.JournalShutException], whose message is
     * the core's, and the sheet that asked shows it. A read that can go on without the journal uses [biohackStoreBlocking].
     */
    fun biohackStoreOrShut(context: Context): BiohackStore =
        if (isSampleMode(context)) {
            checkNotNull(sampleBioStoreProvider) { "Sample BiohackStore provider not initialized" }.invoke(context, null)
        } else {
            BiohackStoreProvider.openOrShut(context)
        }

    /** What [block] reads in the journal. It may run twice, so it only reads ([BiohackStoreProvider.read]). */
    internal inline fun <T> readBiohackStore(context: Context, reader: String, block: (BiohackStore) -> T): JournalResult<T> {
        if (!isSampleMode(context)) return BiohackStoreProvider.read(context, reader, block)
        val sample = biohackStoreBlocking(context, reader) ?: return JournalResult.Shut
        return JournalResult.Done(block(sample))
    }

    /** [block] on the journal, off the main thread. It may write, so it runs once. */
    suspend fun <T> withBiohackStore(context: Context, user: String = "a page", block: suspend (BiohackStore) -> T): JournalResult<T> =
        withContext(Dispatchers.IO) {
            val store = biohackStoreBlocking(context, user) ?: return@withContext JournalResult.Shut
            try {
                JournalResult.Done(block(store))
            } catch (error: Exception) {
                afterJournalError(context, user, error)
            }
        }

    /** What [error] means for a read or a write that does not run again ([BiohackStoreProvider.afterError]). A cancellation goes on. */
    fun afterJournalError(context: Context, user: String, error: Exception): JournalResult<Nothing> {
        if (isSampleMode(context)) throw error
        return BiohackStoreProvider.afterError(context, user, error)
    }

    /**
     * Opens the journal, or finds out why it does not open, before any page draws. A restore closes the start-up barrier while it
     * has the stores, and this waits for as long as that takes: no length of waiting is an answer.
     *
     * One case never ends by waiting. A restore that failed leaves the barrier closed until the next start
     * (`NoopApplication.recoverDoseArchiveBeforeOpeningStores`), and that is said at once ([BiohackStoreProvider.noAnswer]).
     * It does not wait for [com.noop.core.CoreStoreAvailability] to say so: that counts failed opens of the strap's store, and in
     * such a start nobody may have tried one, or it opened. True only for an open journal.
     * With [deferUpgrade], an older file waits for a foreground launch without publishing a hold.
     */
    suspend fun decideJournal(context: Context, deferUpgrade: Boolean = false) = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext false
        while (true) {
            if (deferUpgrade) {
                val answer = BiohackStoreProvider.doorWithoutUpgrade(context)
                if (answer != JournalDoor.Held) return@withContext answer is JournalDoor.Open
            } else if (BiohackStoreProvider.decide(context)) {
                break
            }
            if (com.noop.core.DoseArchive.isRecoveryQuarantined(context)) {
                // The card first, so that the page of the strap's store does not show for a moment.
                com.noop.core.RestoreWayOut.look(context)
                BiohackStoreProvider.noAnswer()
                return@withContext false
            }
            if (deferUpgrade && !BiohackStoreProvider.isHeld(context)) return@withContext false
            kotlinx.coroutines.delay(JOURNAL_DECISION_WAIT_MS)
        }
        BiohackStoreProvider.journalHold.value == null &&
            BiohackStoreProvider.journalStart.value == com.noop.biohack.JournalStart.Known
    }

    private const val JOURNAL_DECISION_WAIT_MS = 100L

    suspend fun deleteDose(
        context: Context,
        id: String,
        ticket: String,
        journalOnly: Boolean,
    ) {
        if (isSampleMode(context)) {
            check(NoopApplication.writerAdmissionOrNull(context)?.removeSampleDose(id) == true) {
                "The sample dose could not be deleted."
            }
            return
        }
        BiohackStoreProvider.deleteDose(context, id, ticket, journalOnly)
    }

    suspend fun <T> changeJournal(
        context: Context,
        action: (BiohackStore) -> T,
    ): T {
        check(!isSampleMode(context)) {
            "Live BiohackStore journal mutations are blocked in Sample Mode."
        }
        return BiohackStoreProvider.changeJournal(context, action)
    }

    /** The core's pass over meal doses at app start (`biohack.mealDoses`): the removals that can still be undone. */
    fun settleMealDosesAtStart(appContext: Context): List<com.noop.core.CoreBiohack.MealRemoval> =
        com.noop.core.CoreFood.settleMealDoses(appContext, null)

    suspend fun <T> readPendingRecovery(
        appContext: Context,
        block: (BiohackStore, kotlinx.coroutines.CoroutineDispatcher) -> List<T>,
    ): JournalResult<List<T>> = BiohackStoreProvider.readPendingRecovery(appContext, block)

    fun readDayBlocking(dayKey: String): CoreDay? = CoreRead.day(dayKey)

    fun readNightsBlocking(fromSec: Long, toSec: Long): List<CoreNight> = CoreRead.nights(fromSec, toSec)

    fun readNapsBlocking(fromSec: Long, toSec: Long): List<CoreNap> = CoreRead.naps(fromSec, toSec)

    fun readHeartRateBlocking(fromSec: Long, toSec: Long): List<CoreHeartPoint> = CoreRead.heartRate(fromSec, toSec)

    /** The night the wearer woke from on [dayKey], with its lowest heart rate. Null when it could not be read. */
    fun readNightOfDayBlocking(dayKey: String): CoreRead.NightOfDay? = CoreRead.nightOfDay(dayKey)

    fun readSeriesBlocking(metric: CoreMetric, fromIso: String, toIso: String): List<CorePoint> =
        CoreRead.series(metric, fromIso, toIso)

    suspend fun readNights(context: Context, fromSec: Long, toSec: Long): List<CoreNight> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                CoreRead.open(context)
                CoreRead.nights(fromSec, toSec)
            }.getOrDefault(emptyList())
        }

    suspend fun readRepoDailyMetrics(
        repo: WhoopRepository,
        sourceId: String,
        fromDay: String,
        toDay: String,
    ): List<DailyMetric> = withContext(Dispatchers.IO) {
        repo.dailyMetrics(sourceId, fromDay, toDay)
    }

    suspend fun readRepoHrBucketsUnion(
        repo: WhoopRepository,
        strapId: String,
        fromSec: Long,
        toSec: Long,
        bucketSec: Long = 60L,
    ): List<HrBucket> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            repo.hrBucketsUnion(strapId, fromSec, toSec, bucketSec)
        }.getOrDefault(emptyList())
    }

    suspend fun readRepoWorkouts(
        repo: WhoopRepository,
        strapId: String,
        fromSec: Long,
        toSec: Long,
        limit: Int = 64,
    ): List<WorkoutRow> = withContext(Dispatchers.IO) {
        repo.workouts(strapId, fromSec, toSec, limit = limit)
    }

    suspend fun readRepoImportedSourceIds(repo: WhoopRepository, strapId: String): List<String> =
        withContext(Dispatchers.IO) { repo.importedSourceIds(strapId) }

    suspend fun ensureRepoSharedJournalHydration(repo: WhoopRepository) =
        withContext(Dispatchers.IO) { repo.ensureSharedJournalHydration() }

    suspend fun readMergedJournalFromRepo(
        repo: WhoopRepository,
        strapId: String,
        fromDay: String,
        toDay: String,
    ): List<JournalEntry> = withContext(Dispatchers.IO) {
        readMergedJournal(repo, strapId, fromDay, toDay)
    }

    fun readPondSeriesTripletBlocking(
        context: Context,
        fromIso: String,
        toIso: String,
    ): Triple<List<CorePoint>, List<CorePoint>, List<CorePoint>> {
        if (isSampleMode(context)) {
            samplePondSeriesTripletProvider?.let { return it(context, fromIso, toIso) }
            return Triple(emptyList(), emptyList(), emptyList())
        }
        CoreRead.open(context)
        val sleep = CoreRead.series(CoreMetric.SleepMinutes, fromIso, toIso)
        val charge = CoreRead.series(CoreMetric.Charge, fromIso, toIso)
        val effort = CoreRead.series(CoreMetric.Effort, fromIso, toIso)
        return Triple(sleep, charge, pondStrainSeries(effort))
    }

    /**
     * The Pond's strain series: the core's stored 0–100 Effort series on WHOOP's 0–21 Strain, the scale the Pond's
     * rest rule compares on (`ActivityUnlockLedger.MAX_REST_HONORED_STRAIN = 8.0`). Converted here, once, as the series
     * leaves the data layer; the sample provider above already supplies 0–21 and is not converted.
     */
    internal fun pondStrainSeries(effort: List<CorePoint>): List<CorePoint> =
        effort.mapNotNull { p -> GooseLogic.effortToWhoopStrain(p.value)?.let { p.copy(value = it) } }

    fun foodWriteRevisionsFlow(): StateFlow<Long> = CoreFood.writeRevisions

    fun foodWriteRevisionValue(): Long = CoreFood.writeRevision

    fun storeRevisionFlow(): StateFlow<Long> = CoreReaderState.storeRevision

    fun readerScopeToken(): String = CoreReaderState.readerScopeToken()

    fun readStressDayBlocking(context: Context, dayKey: String): CoreStressDay? =
        CoreStress.day(dayKey, personalBaseline = NoopPrefs.stressPersonalBaseline(context))

    fun readFoodDayBlocking(dayKey: String): CoreFoodDay? = CoreFood.day(dayKey)

    fun readFoodDayMealsBlocking(dayKey: String): List<CoreFoodMeal> =
        CoreFood.day(dayKey)?.meals.orEmpty()

    suspend fun readEnergyDetailPointsBlocking(
        context: Context,
        dayKey: String,
        dismissedWorkouts: List<String>,
    ): List<CoreEnergyPoint> = withContext(Dispatchers.IO) {
        CoreEnergyDetail.read(context, dayKey, "seven_day", dismissedWorkouts)?.points.orEmpty()
    }

    fun searchCoreFoodBlocking(query: String, limit: Int): List<CoreFoodItem> =
        CoreFood.search(query, limit)

    fun makeCoreFoodRecipeBlocking(name: String, ids: List<String>, servings: Double, id: String): CoreFoodItem? =
        CoreFood.makeRecipe(name, ids, servings, id)

    fun readChargeProvenanceForDay(dayKey: String): ChargeProvenance? = CoreChargeProvenance.forDay(dayKey)

    /**
     * [selectedDate]'s sleep need, at most [SleepNeed.CARRY_NIGHTS] nights old ([SleepNeed.pick]), from the raw stored
     * `sleep_need_min` rows of that night and the three before it, under the computed ids with the active strap's first
     * (the first id wins a night), as the iPhone's `readSleepNeeds` reads them. Never the sleep-debt ledger: the core
     * fills each ledger day with a need of any age or the 8-hour cold start, so a gap or a stored 0 would never show.
     */
    suspend fun readSleepNeed(handle: GooseRepoHandle, strapId: String, selectedDate: LocalDate): SleepNeed? {
        val rows = TrendsAndPhysiologyStore.readStoredMetricSeries(
            handle.repository(), strapId, RestTraitLookup.NEED_KEY,
            selectedDate.minusDays(SleepNeed.CARRY_NIGHTS).toString(), selectedDate.toString(),
        )
        return SleepNeed.pick(rows, selectedDate)
    }

    fun readSleepEpochsForDay(dayKey: String) = CoreSleepProvenance.epochsForDay(dayKey)

    // ---------------------------------------------------------------- handle overloads (Gate 1 P1-5)
    // The same reads, taking the handle a screen has rather than the repository it must not hold.

    suspend fun readRepoDailyMetrics(handle: GooseRepoHandle, sourceId: String, fromDay: String, toDay: String):
        List<DailyMetric> = readRepoDailyMetrics(handle.repository(), sourceId, fromDay, toDay)

    suspend fun readRepoHrBucketsUnion(handle: GooseRepoHandle, strapId: String, fromSec: Long, toSec: Long,
                                       bucketSec: Long = 60L): List<HrBucket> =
        readRepoHrBucketsUnion(handle.repository(), strapId, fromSec, toSec, bucketSec)

    suspend fun readRepoWorkouts(handle: GooseRepoHandle, strapId: String, fromSec: Long, toSec: Long,
                                 limit: Int = 64): List<WorkoutRow> =
        readRepoWorkouts(handle.repository(), strapId, fromSec, toSec, limit)

    suspend fun readRepoImportedSourceIds(handle: GooseRepoHandle, strapId: String): List<String> =
        readRepoImportedSourceIds(handle.repository(), strapId)

    suspend fun ensureRepoSharedJournalHydration(handle: GooseRepoHandle) =
        ensureRepoSharedJournalHydration(handle.repository())

    suspend fun readMergedJournalFromRepo(handle: GooseRepoHandle, strapId: String, fromDay: String, toDay: String):
        List<JournalEntry> = readMergedJournalFromRepo(handle.repository(), strapId, fromDay, toDay)
}
