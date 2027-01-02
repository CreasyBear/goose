package com.noop.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.analytics.ChargeProvenanceCsv
import com.noop.analytics.SleepStagedCsv
import com.noop.biohack.Bedtime
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.BiohackTrialStoreOps
import com.noop.biohack.BiomarkerCoreBridge
import com.noop.biohack.CaffeineDoseProposal
import com.noop.biohack.CaffeineRiskTier
import com.noop.biohack.ConfounderType
import com.noop.biohack.DailyTrialObservation
import com.noop.biohack.DoseEvent
import com.noop.biohack.EvidenceEntry
import com.noop.biohack.FrozenTrialProtocol
import com.noop.biohack.JournalBehaviorRow
import com.noop.biohack.JournalCatalogDescriptor
import com.noop.biohack.JournalCovariate
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.JournalImpactStatus
import com.noop.biohack.JournalProposal
import com.noop.biohack.JournalResult
import com.noop.biohack.JournalSentenceParser
import com.noop.biohack.MealTimingProposal
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.Nof1ProtocolEngine
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkCoreAdapter
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkStepMarker
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.ProtocolState
import com.noop.biohack.SaidRefusal
import com.noop.biohack.StackCompound
import com.noop.ui.biohack.StackDose
import com.noop.ui.biohack.saveAsStack
import com.noop.biohack.TrialActivationResult
import com.noop.biohack.TrialRecord
import com.noop.biohack.captureOffsetSeconds
import com.noop.biohack.captureWindowSec
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.savedAndNot
import com.noop.biohack.journalNotWrittenWords
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.GooseSeriesStats
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkTrialAdvice
import com.noop.biohack.pk.PkTrialProtocolAdvice
import com.noop.core.CoreAgeLess
import com.noop.core.CoreBiohack
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreDailyRows
import com.noop.core.CoreFood
import com.noop.core.CoreGooseWire
import com.noop.core.CoreHydratedStore
import com.noop.core.CoreJournal
import com.noop.core.CoreRead
import com.noop.core.CoreReaderScope
import com.noop.core.CoreReaderState
import com.noop.core.CoreRuntime
import com.noop.core.CoreSleepEpochs
import com.noop.core.CoreSleepProvenance
import com.noop.core.CoreStoreError
import com.noop.core.CoreUserInputs
import com.noop.core.CoreUserInputs.JournalWriteScope
import com.noop.core.DayKey
import com.noop.core.HasFoodLogsRequest
import com.noop.core.Result as BridgeResult
import com.noop.core.StorePort
import com.noop.core.requireStore
import com.noop.core.runCatchingCancellable
import com.noop.corebridge.FoodAdapter
import com.noop.domain.ChartHit
import com.noop.domain.CorruptJournalCatalog
import com.noop.domain.DAILY_NOTE_CANONICAL
import com.noop.domain.DayWindow
import com.noop.domain.GooseDayProvenance
import com.noop.domain.GooseLogic
import com.noop.domain.GooseSessionClocks
import com.noop.domain.JOURNAL_DEVICE_ID
import com.noop.domain.JournalCatalog
import com.noop.domain.JournalCatalogItem
import com.noop.domain.JournalKind
import com.noop.domain.PlotX
import com.noop.domain.ValueState
import com.noop.domain.isDailyNoteQuestion
import com.noop.domain.loadJournalCatalogItems
import com.noop.domain.normJournalKey
import com.noop.domain.readMergedJournal
import com.noop.ingest.ActivityFileImporter
import com.noop.ingest.AppleHealthImporter
import com.noop.ingest.HealthConnectImporter
import com.noop.ingest.LiftingImporter
import com.noop.ingest.NutritionCsvImporter
import com.noop.ingest.WearableExportImporter
import com.noop.ingest.WhoopCsvImporter
import com.noop.prefs.NoopPrefs
import com.noop.readmodel.BehaviourImpactProjection
import com.noop.readmodel.FailureReason
import com.noop.readmodel.FoodDayProjection
import com.noop.readmodel.FoodDayRequest
import com.noop.readmodel.FoodDayState
import com.noop.readmodel.FoodMealSummary
import com.noop.readmodel.LoadState
import com.noop.ui.biohack.WeighedDose
import com.noop.ui.biohack.doseNotSaved
import com.noop.ui.presenter.JournalCohortView
import com.noop.ui.presenter.ToolsAndMorePresenter
import com.noop.ui.presenter.TrialDaySnapshot
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.SamplePkTelemetrySource
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/**
 * Local/imported biometric history provenance used when live BLE sync has not occurred yet.
 */
internal data class LocalBiometricHistoryProvenance(
    val hasLocalHistory: Boolean = false,
    val isImported: Boolean = false,
    val latestDay: LocalDate? = null,
    val latestNightEndSec: Long? = null,
)

/**
 * Data source row counts for Settings -> Data Sources.
 */
internal data class DataSourceCountsSnapshot(
    val whoopDays: Int,
    val whoopWorkouts: Int,
    val appleDays: Int,
    val appleWorkouts: Int,
    val hcDays: Int,
    val hcWorkouts: Int,
    val nutritionDays: Int,
    val liftingWorkouts: Int,
    val activityFiles: Int,
    val wearableDays: Int,
)

/**
 * Database storage metrics for diagnostics bundles.
 */
internal data class DbStorageMetrics(
    val dbBytes: Long,
    val rows: Map<String, Int>,
    val rowBytes: Map<String, Int>,
)

/**
 * Off-main store gateway for M5 tools, Settings, Diagnostics, Strap Hub, Data Sources,
 * Backup/Export, Bloodwork, Experiments, and AppViewModel data probes.
 * Zero `com.noop.ui` or `androidx.compose` imports.
 */
internal object ToolsAndMoreStore {

    const val WHOOP_DB_NAME: String = WhoopDatabase.DB_NAME
    const val WHOOP_DB_SCHEMA_VERSION: Int = WhoopDatabase.SCHEMA_VERSION

    fun currentDataRevision(): Long = CoreReaderState.dataRevision.value

    fun currentBiohackGeneration(): Long = BiohackMutationSignal.generation.value

    fun isSqliteBusyThrowable(t: Throwable): Boolean =
        generateSequence(t) { it.cause }.filterIsInstance<SQLiteException>().firstOrNull() is SQLiteDatabaseLockedException

    fun isSqliteThrowable(t: Throwable): Boolean =
        generateSequence(t) { it.cause }.filterIsInstance<SQLiteException>().firstOrNull() != null

    fun hasAnyBiohackData(context: Context): Boolean {
        val store = BiohackStoreProvider.openOrNull(context, "what is on this phone") ?: return false
        return store.listAllDoses().isNotEmpty() ||
            store.listSchedules().isNotEmpty() ||
            store.listTrials().isNotEmpty()
    }

    suspend fun hasAnyFoodLogs(): Boolean =
        StorePort.hasFoodLogs(HasFoodLogsRequest()).requireStore().value

    suspend fun readCoreRrTimed(deviceId: String, lo: Long, hi: Long, limit: Int): List<RrTimedRow>? =
        withContext(Dispatchers.IO) {
            runCatchingCancellable { CoreHydratedStore.rrTimed(deviceId, lo, hi, limit) }.getOrNull()
        }

    suspend fun readDbStorageMetrics(context: Context, repo: WhoopRepository): DbStorageMetrics =
        withContext(Dispatchers.IO) {
            val dbPath = context.getDatabasePath(WhoopDatabase.DB_NAME)
            var dbBytes = 0L
            for (suffix in listOf("", "-wal", "-shm")) {
                val f = File(dbPath.path + suffix)
                if (f.exists()) dbBytes += f.length()
            }
            val rows = repo.storageRowCounts()
            val rowBytes = StorageFootprint(WhoopDatabase.get(context)).byteEstimates(rows)
            DbStorageMetrics(
                dbBytes = dbBytes,
                rows = rows,
                rowBytes = rowBytes,
            )
        }

    fun hasCurrentAcquisitionLedger(context: Context, name: String, expectedVersion: Int): Boolean {
        val file = context.getDatabasePath(name)
        if (!file.exists()) return false
        StoreFile.open(file.path, SQLiteDatabase.OPEN_READONLY).use {
            check(it.version == expectedVersion)
        }
        return true
    }

    suspend fun exportChargeProvenanceCsv(context: Context, from: String, to: String): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            CoreRead.open(context)
            val rows = checkNotNull(CoreChargeProvenance.forRange(from, to))
            rows.size to ChargeProvenanceCsv.format(rows)
        }

    suspend fun exportStagedNightsCsv(context: Context, today: LocalDate, zone: ZoneId): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            CoreRead.open(context)
            val nights = ArrayList<Pair<String, CoreSleepEpochs.Night>>()
            for (back in 0L until 30L) {
                val dayKey = today.minusDays(back).toString()
                val resp = CoreSleepProvenance.epochsForDay(dayKey, includeFeatures = true)
                    ?: error("Unable to read staged nights")
                resp.nights.forEach { nights.add(dayKey to it) }
            }
            require(nights.isNotEmpty()) { "No staged nights available" }
            nights.size to SleepStagedCsv.format(nights, zone)
        }

    suspend fun readRepoHrAndRr(
        repo: WhoopRepository,
        deviceId: String,
        from: Long,
        to: Long,
        limit: Int,
        isHr: Boolean,
    ): Any = if (isHr) repo.hrTimed(deviceId, from, to, limit) else repo.rrTimed(deviceId, from, to, limit)

    suspend fun readRepoHrTimed(repo: WhoopRepository, deviceId: String, from: Long, to: Long, limit: Int): List<HrTimedRow> =
        withContext(Dispatchers.IO) { repo.hrTimed(deviceId, from, to, limit) }

    suspend fun readRepoRrTimed(repo: WhoopRepository, deviceId: String, from: Long, to: Long, limit: Int): List<RrTimedRow> =
        withContext(Dispatchers.IO) { repo.rrTimed(deviceId, from, to, limit) }

    suspend fun readLocalBiometricHistoryProvenance(
        context: Context,
        repo: WhoopRepository,
        activeStrapId: String,
        recentDays: List<DailyMetric>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): LocalBiometricHistoryProvenance = withContext(Dispatchers.IO) {
        if (GooseStoreGateway.isSampleMode(context)) return@withContext LocalBiometricHistoryProvenance()
        CoreRead.open(context)
        val latestMetric = recentDays.maxByOrNull { it.day }
            ?: runCatchingCancellable {
                repo.dailyMetrics(WhoopRepository.WHOOP_SOURCE, "0000-01-01", "9999-12-31")
                    .maxByOrNull { it.day }
            }.getOrNull()
        val latestNight = runCatchingCancellable {
            val horizon = System.currentTimeMillis() / 1000L + 86_400L
            CoreRead.nights(0L, horizon).maxByOrNull { it.endTs }
        }.getOrNull()
        val hasAnyCoreDay = runCatchingCancellable { CoreDailyRows.hasAnyDay() == true }.getOrDefault(false)
        val latestDay = latestMetric?.let { runCatchingCancellable { LocalDate.parse(it.day) }.getOrNull() }
            ?: latestNight?.endTs?.takeIf { it > 0L }?.let {
                Instant.ofEpochSecond(it).atZone(zone).toLocalDate()
            }
        val isImported = when {
            latestMetric != null ->
                latestMetric.deviceId == WhoopRepository.WHOOP_SOURCE ||
                    latestMetric.deviceId == WhoopRepository.APPLE_HEALTH_SOURCE ||
                    latestMetric.deviceId == WhoopRepository.HEALTH_CONNECT_SOURCE ||
                    GooseLogic.provenanceForDailyMetric(latestMetric) == GooseDayProvenance.WhoopCsvImport
            latestNight != null ->
                activeStrapId == WhoopRepository.WHOOP_SOURCE ||
                    activeStrapId == WhoopRepository.APPLE_HEALTH_SOURCE ||
                    activeStrapId == WhoopRepository.HEALTH_CONNECT_SOURCE
            else -> false
        }
        LocalBiometricHistoryProvenance(
            hasLocalHistory = latestMetric != null || latestNight != null || hasAnyCoreDay,
            isImported = isImported,
            latestDay = latestDay,
            latestNightEndSec = latestNight?.endTs?.takeIf { it > 0L },
        )
    }

    suspend fun readEcgWorkoutsAndJournal(
        repo: WhoopRepository,
        activeStrapId: String,
        minTs: Long,
        maxTs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Pair<List<WorkoutRow>, Map<String, List<JournalEntry>>> = withContext(Dispatchers.IO) {
        // Before 04:00 the journal day is still the day before.
        val fromDay = Instant.ofEpochSecond(minTs).atZone(zone).toLocalDate().minusDays(1).toString()
        val toDay = Instant.ofEpochSecond(maxTs).atZone(zone).toLocalDate().toString()
        val strapIds = WhoopRepository.importedSourceIdsFor(activeStrapId)
        val workouts = runCatchingCancellable {
            strapIds.flatMap { dev -> repo.workouts(dev, minTs, maxTs) }
        }.getOrNull().orEmpty()
        val journal = runCatchingCancellable {
            readMergedJournal(repo, activeStrapId, fromDay, toDay).groupBy { it.day }
        }.getOrNull().orEmpty()
        workouts to journal
    }

    suspend fun readDataSourceCounts(
        repo: WhoopRepository,
        strapId: String,
        whoopDaysCount: Int,
        nowSec: Long,
    ): DataSourceCountsSnapshot = withContext(Dispatchers.IO) {
        DataSourceCountsSnapshot(
            whoopDays = whoopDaysCount,
            whoopWorkouts = repo.workoutsUnion(strapId, 0L, nowSec).size,
            appleDays = repo.appleDailyCount(WhoopRepository.APPLE_HEALTH_SOURCE, "0000-01-01", "9999-12-31"),
            appleWorkouts = repo.workoutsCount(WhoopRepository.APPLE_HEALTH_SOURCE, 0L, nowSec),
            hcDays = repo.appleDailyCount(WhoopRepository.HEALTH_CONNECT_SOURCE, "0000-01-01", "9999-12-31"),
            hcWorkouts = repo.workoutsCount(WhoopRepository.HEALTH_CONNECT_SOURCE, 0L, nowSec),
            nutritionDays = repo.metricSeriesKeyCount(NutritionCsvImporter.SOURCE_ID, "calories_in"),
            liftingWorkouts = repo.workoutsCount(LiftingImporter.SOURCE_ID, 0L, nowSec),
            activityFiles = repo.workoutsCount(ActivityFileImporter.SOURCE_ID, 0L, nowSec),
            wearableDays = WearableExportImporter.Brand.entries.sumOf {
                repo.metricSeriesKeyCount(it.sourceId, "rhr") +
                    repo.metricSeriesKeyCount(it.sourceId, "sleep_total_min")
            },
        )
    }

    /** What the strap said about its charge in the last 14 days, oldest first. It throws when the store does not answer. */
    suspend fun readStrapCharges(handle: GooseRepoHandle, strapId: String, nowSec: Long): List<BatterySample> =
        withContext(Dispatchers.IO) { handle.repository().batterySamples(strapId, from = nowSec - 14 * 86_400L, to = nowSec, limit = 10_000) }

    /** The newest heart rate of the strap on this phone. */
    suspend fun readNewestHeartRate(handle: GooseRepoHandle, strapId: String): Long? =
        withContext(Dispatchers.IO) { handle.repository().latestHrSampleTs(strapId) }

    /** Every trial of the journal, for the row on More. */
    suspend fun readTrials(context: Context): JournalResult<List<TrialRecord>> = withContext(Dispatchers.IO) {
        BiohackStoreProvider.read(context, "the page More") { it.listTrials() }
    }

    /** What Healthspan has worked out, or null when the core did not answer. */
    suspend fun readHealthspan(context: Context): CoreAgeLess.Output? = withContext(Dispatchers.IO) { CoreAgeLess.snapshot(context) }

    /** The Sample seed owns its draws in the isolated journal. Never consult a repository mirror on this path. */
    internal fun readSampleBloodwork(app: NoopApplication): JournalResult<BiomarkerCoreBridge.UnifiedBiomarkerSnapshot> {
        if (!app.isSampleProcess || app.writerAdmission.isSampleMode) return JournalResult.Shut
        return BiohackStoreProvider.read(app, "Sample blood markers") { store ->
            BiomarkerCoreBridge.mergeUnifiedPanels(store.listBiomarkerPanels(), emptyList())
        }
    }

    suspend fun loadUnifiedBloodworkSnapshot(
        context: Context,
        repo: WhoopRepository,
        activeStrapId: String,
        selectedDate: LocalDate,
    ): JournalResult<BiomarkerCoreBridge.UnifiedBiomarkerSnapshot> = withContext(Dispatchers.IO) {
        BiohackStoreProvider.read(context, "the bloodwork page") { store ->
            BiomarkerCoreBridge.loadUnifiedSnapshot(
                store = store,
                repo = repo,
                deviceIds = listOf(BiomarkerCoreBridge.DEFAULT_LAB_DEVICE_ID, activeStrapId),
            )
        }
    }

    internal fun bloodworkGeneration(context: Context): Long =
        NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 0L

    internal fun bloodworkAllowed(context: Context, generation: Long): Boolean {
        val writer = NoopApplication.writerAdmissionOrNull(context)
        return !com.noop.sample.inSample() && !GooseSessionClocks.current().capture().isSample &&
            writer?.isSampleMode != true && writer?.isQuarantined != true && writer?.isStartupBarrierOpen != false &&
            writer?.currentScopedRestoreToken() == null && generation == (writer?.currentGeneration() ?: 0L)
    }

    /** Null when the document cannot be read. The second value distinguishes the size limit. */
    suspend fun importBloodworkCsvUri(
        context: Context,
        repo: WhoopRepository,
        uri: android.net.Uri,
        generation: Long = bloodworkGeneration(context),
    ): Pair<JournalResult<BiomarkerCoreBridge.UnifiedImportOutcome>?, Boolean> = withContext(Dispatchers.IO + GooseSessionClocks.element()) {
        if (!bloodworkAllowed(context, generation)) return@withContext JournalResult.Shut to false
        var fileTooLarge = false
        val text = runCatchingCancellable {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BiomarkerCoreBridge.readTextCapped(stream).also { if (it == null) fileTooLarge = true }
            }
        }.getOrNull()
        text?.let { importBloodworkCsvText(context, repo, it, generation) } to fileTooLarge
    }

    suspend fun importBloodworkCsvText(
        context: Context,
        repo: WhoopRepository,
        csv: String,
        generation: Long = bloodworkGeneration(context),
    ): JournalResult<BiomarkerCoreBridge.UnifiedImportOutcome> = withContext(Dispatchers.IO + GooseSessionClocks.element()) {
        fun current() = bloodworkAllowed(context, generation)
        if (!current()) return@withContext JournalResult.Shut
        val parsed = BiomarkerCoreBridge.parseForImport(csv)
        if (!current()) return@withContext JournalResult.Shut
        BiomarkerCoreBridge.refusal(parsed)?.let { return@withContext JournalResult.Done(it) }
        val writer = NoopApplication.writerAdmissionOrNull(context)
        suspend fun persist(): JournalResult<BiomarkerCoreBridge.UnifiedImportOutcome> {
            if (!current()) return JournalResult.Shut
            val store = BiohackStoreProvider.openOrNull(context, "the bloodwork import") ?: return JournalResult.Shut
            return JournalResult.Done(BiomarkerCoreBridge.persistImport(parsed, store, repo, ::current))
        }
        // Do not pass exceptions containing source text to the journal logger or replay a failed write.
        runCatchingCancellable {
            if (writer == null) persist() else when (val admitted =
                writer.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, generation) { persist() }) {
                is ProcessWriterAdmission.AdmissionResult.Executed -> admitted.value
                else -> JournalResult.Shut
            }
        }.getOrDefault(JournalResult.Failed)
    }

    suspend fun readBloodworkWearableSeries(
        context: Context,
        fromIso: String,
        toIso: String,
    ): Triple<List<Pair<String, Double>>, List<Pair<String, Double>>, List<Pair<String, Double>>> =
        withContext(Dispatchers.IO) {
            CoreRead.open(context)
            Triple(
                CoreRead.series(CoreRead.Metric.RestingHr, fromIso, toIso).map { it.day to it.value },
                CoreRead.series(CoreRead.Metric.Hrv, fromIso, toIso).map { it.day to it.value },
                CoreRead.series(CoreRead.Metric.SleepMinutes, fromIso, toIso).map { it.day to it.value },
            )
        }

    /** Everything the page reads in the dose journal for one day, read in one go: no store leaves with it. */
    data class ExperimentJournal(
        val activeTrial: TrialRecord?,
        val evidence: List<EvidenceEntry>,
        val stack: List<StackCompound>,
        val doses: List<DoseEvent>,
        val metabolicLog: MetabolicDayLog?,
        val nextTrialNumber: Int,
        val customCompounds: List<PkCompoundSpec>,
        val compoundOverrides: List<PkCompoundOverride>,
    )

    data class RealExperimentDayRaw(
        val journal: ExperimentJournal,
        /** The day that holds the night after the selected day's doses, the night a trial sets against them. */
        val nightAfter: CoreRead.Day?,
        val foodDayState: LoadState<FoodDayState>,
        val sourceRevision: Long = 0L,
    )

    suspend fun loadRealExperimentDayRaw(
        context: Context,
        selectedDate: LocalDate,
        dayKey: String,
        window: LongRange,
        metabolicMutex: Mutex,
        zone: ZoneId = ZoneId.systemDefault(),
    ): JournalResult<RealExperimentDayRaw> = withContext(Dispatchers.IO) {
        val read = BiohackStoreProvider.read(context, "the experiments page") { store ->
            ExperimentJournal(
                activeTrial = store.activeTrial(),
                evidence = store.listEvidence(),
                stack = store.listStack(),
                doses = store.dosesForWindow(window.first, window.last),
                metabolicLog = metabolicMutex.withLock { store.metabolicLog(dayKey) },
                nextTrialNumber = BiohackTrialStoreOps.nextTrialNumber(store),
                customCompounds = store.listCustomCompounds(),
                compoundOverrides = store.listCompoundOverrides(),
            )
        }
        val journal = when (read) {
            is JournalResult.Done -> read.value
            JournalResult.Shut -> return@withContext JournalResult.Shut
            JournalResult.Failed -> return@withContext JournalResult.Failed
        }
        val coreReady = runCatchingCancellable {
            CoreRead.open(context)
            true
        }.getOrDefault(false)
        if (!coreReady) {
            return@withContext JournalResult.Done(
                RealExperimentDayRaw(
                    journal = journal,
                    nightAfter = null,
                    foodDayState = LoadState.Unavailable(FailureReason.Unavailable),
                ),
            )
        }

        // DC-P3FBW-279 + ERR-1/BRIDGE-3: bind next-night observation and day nutrition to the exact same source revision,
        // and preserve failed nutrition reads as LoadState.Unavailable rather than collapsing them to null ("0 meals").
        var attempt = 0
        while (attempt < 2) {
            attempt++
            val before = CoreRuntime.readerScopeSnapshot()
            val nightAfter = runCatchingCancellable {
                CoreRead.day(selectedDate.plusDays(1).toString())
            }.getOrNull()
            val foodReply = FoodAdapter.foodDay(
                FoodDayRequest(
                    generation = before.generation,
                    sessionId = before.scope.activeDeviceId.ifBlank { "live" },
                    sourceRevision = before.revision,
                    nowSec = Instant.now().epochSecond,
                    dayISO = dayKey,
                    zoneID = zone.id,
                    fromSec = window.first,
                    throughSec = window.last,
                ),
            )
            val foodDayState: LoadState<FoodDayState> = when (foodReply) {
                is BridgeResult.Ok -> LoadState.Loaded(foodDayProjectionToState(foodReply.value))
                is BridgeResult.Err -> {
                    // Fallback to direct CoreFood.day read only if FoodAdapter reports unavailable, keeping read errors distinct.
                    val directRead = runCatchingCancellable { CoreFood.day(dayKey) }
                    when {
                        directRead.isFailure -> LoadState.Unavailable(foodReply.error.toFailureReason())
                        directRead.getOrNull() == null -> LoadState.Unavailable(foodReply.error.toFailureReason())
                        else -> LoadState.Loaded(coreFoodDayToState(directRead.getOrNull()!!, dayKey, zone, before.generation, before.revision))
                    }
                }
            }
            val after = CoreRuntime.readerScopeSnapshot()
            if (after.scope == before.scope && after.revision == before.revision) {
                return@withContext JournalResult.Done(
                    RealExperimentDayRaw(
                        journal = journal,
                        nightAfter = nightAfter,
                        foodDayState = foodDayState,
                        sourceRevision = after.revision,
                    ),
                )
            }
            if (after.scope != before.scope) {
                return@withContext JournalResult.Failed
            }
        }
        JournalResult.Failed
    }

    /** The core's rest and sick days from [from] to [to]; null when it could not say, which is not "none". */
    fun daysLeftOutBlocking(context: Context, from: String, to: String): Set<String>? = runCatching {
        CoreRead.open(context)
        CoreRead.daysLeftOut(from, to)
    }.getOrNull()

    /** Null when the core, the journal or the rest and sick days could not be read. An empty journal gives empty rows. */
    suspend fun loadRealPromotableFindingsRaw(
        context: Context,
        selectedDate: LocalDate,
    ): Triple<List<JournalBehaviorRow>, Map<String, Map<LocalDate, Double>>, Set<String>>? =
        withContext(Dispatchers.IO) {
            val coreReady = runCatchingCancellable {
                CoreRead.open(context)
                true
            }.getOrDefault(false)
            if (!coreReady) return@withContext null
            runCatchingCancellable {
                val snap = CoreRuntime.readerScopeSnapshot()
                val dayKey = selectedDate.toString()
                val startDate = selectedDate.minusDays(364)
                val priorDate = startDate.minusDays(1)
                val fromKey = startDate.toString()
                val journalEntries = CoreJournal.impactDays(fromKey, dayKey)?.map {
                    JournalEntry(CoreJournal.NATIVE_SOURCE, it.day, it.question, it.answeredYes, it.notes, it.numericValue)
                } ?: return@runCatchingCancellable null
                if (journalEntries.isEmpty()) return@runCatchingCancellable Triple(emptyList(), emptyMap(), emptySet())
                val catalog = JournalCatalog.resolve(emptyList(), loadJournalCatalogItems(context))
                val behaviorRows = toImpactBehaviorRows(journalEntries, catalog)
                fun readSeriesMap(metric: CoreRead.Metric, from: LocalDate, to: LocalDate): Map<LocalDate, Double> =
                    checkNotNull(CoreRead.seriesResult(metric, from.toString(), to.toString()).valueOrNull()).mapNotNull { pt ->
                        if (pt.isOpen || pt.isBeingWorkedOut) return@mapNotNull null
                        runCatchingCancellable { LocalDate.parse(pt.day) }.getOrNull()?.let { it to pt.value }
                    }.toMap()
                val hrv = readSeriesMap(CoreRead.Metric.Hrv, priorDate, selectedDate)
                val sleep = readSeriesMap(CoreRead.Metric.SleepMinutes, priorDate, selectedDate)
                val rhr = readSeriesMap(CoreRead.Metric.RestingHr, priorDate, selectedDate)
                val outcomesAndCovariates = mapOf(
                    "Recovery %" to readSeriesMap(CoreRead.Metric.Charge, startDate, selectedDate),
                    "HRV (ms)" to hrv,
                    "Resting HR" to rhr,
                    "SleepMinutes" to sleep,
                )
                // The rest and sick days are the core's. Without them there is no comparison.
                val leftOut = CoreRead.daysLeftOut(fromKey, dayKey) ?: return@runCatchingCancellable null
                val afterSnap = CoreRuntime.readerScopeSnapshot()
                if (afterSnap.scope != snap.scope || afterSnap.generation != snap.generation) {
                    return@runCatchingCancellable null
                }
                Triple(behaviorRows, outcomesAndCovariates, leftOut)
            }.getOrNull()
        }

    fun realBiohackStore(context: Context): BiohackStore? = BiohackStoreProvider.openOrNull(context, "the lab")

    /**
     * The day's log for a change to it, or null when the day has none. A shut journal is thrown and never read as "none": the
     * change would be saved over the day that is there.
     */
    fun readMetabolicLog(context: Context, dayKey: String): MetabolicDayLog? =
        BiohackStoreProvider.openOrShut(context).metabolicLog(dayKey)

    fun saveMetabolicLog(context: Context, log: MetabolicDayLog) =
        BiohackStoreProvider.openOrShut(context).saveMetabolicLog(log)

    fun saveTrial(context: Context, trial: TrialRecord) =
        BiohackStoreProvider.openOrShut(context).saveTrial(trial)

    fun activateNewTrialResult(
        context: Context,
        nowSec: Long,
        expectedActiveTrialId: String? = null,
        verifyExpectedActive: Boolean = false,
        create: (trialId: String, hypothesisId: String) -> TrialRecord,
    ): TrialActivationResult = BiohackTrialStoreOps.activateNewTrialResult(
        store = BiohackStoreProvider.openOrShut(context),
        nowSec = nowSec,
        expectedActiveTrialId = expectedActiveTrialId,
        verifyExpectedActive = verifyExpectedActive,
        buildTrial = create,
    )

    fun activateNewTrial(
        context: Context,
        nowSec: Long,
        expectedActiveTrialId: String? = null,
        verifyExpectedActive: Boolean = false,
        create: (trialId: String, hypothesisId: String) -> TrialRecord,
    ): TrialRecord? = activateNewTrialResult(
        context = context,
        nowSec = nowSec,
        expectedActiveTrialId = expectedActiveTrialId,
        verifyExpectedActive = verifyExpectedActive,
        create = create,
    ).activated

    fun nextTrialNumber(context: Context): Int =
        BiohackTrialStoreOps.nextTrialNumber(BiohackStoreProvider.openOrShut(context))

    // Section 7 frozen check-in & behaviour helper entry points on ToolsAndMoreStore

    fun checkInRows(
        dayKey: String,
        proposals: List<JournalProposal>,
        note: String?,
        words: (String?) -> String? = { it },
    ): List<JournalEntry> = com.noop.data.checkInRows(dayKey, proposals, note, words)

    suspend fun storeCheckIn(
        context: Context,
        store: CoreUserInputs,
        dayKey: String,
        rows: List<JournalEntry>,
        caffeine: List<DoseEvent>,
        mealTiming: MealTimingProposal?,
        metabolicMutex: Mutex,
        formId: String,
        zone: ZoneId,
    ): CheckInStored = com.noop.data.storeCheckIn(
        context = context,
        store = store,
        dayKey = dayKey,
        rows = rows,
        caffeine = caffeine,
        mealTiming = mealTiming,
        metabolicMutex = metabolicMutex,
        formId = formId,
        zone = zone,
    )

    suspend fun saveCheckInDraft(
        context: Context,
        store: CoreUserInputs,
        dayKey: String,
        confirmedProposals: List<JournalProposal>,
        caffeineDoses: List<CaffeineDoseProposal>,
        mealTiming: MealTimingProposal?,
        dailyNoteText: String?,
        saveDailyNote: Boolean,
        metabolicMutex: Mutex,
        zone: ZoneId = GooseSessionClocks.current().zone,
        formId: String = "checkin_${UUID.randomUUID()}",
    ): kotlin.Result<CheckInStored> = com.noop.data.saveCheckInDraft(
        context = context,
        store = store,
        dayKey = dayKey,
        confirmedProposals = confirmedProposals,
        caffeineDoses = caffeineDoses,
        mealTiming = mealTiming,
        dailyNoteText = dailyNoteText,
        saveDailyNote = saveDailyNote,
        metabolicMutex = metabolicMutex,
        zone = zone,
        formId = formId,
    )

    fun buildCheckInCaffeineDoseEvent(
        dayKey: String,
        index: Int,
        dose: CaffeineDoseProposal,
        zone: ZoneId = GooseSessionClocks.current().zone,
        nowEpochSec: Long = GooseSessionClocks.current().nowSec(),
    ): DoseEvent = com.noop.data.buildCheckInCaffeineDoseEvent(dayKey, index, dose, zone, nowEpochSec)

    suspend fun loadExperimentsDayOffMain(
        context: Context,
        selectedDate: LocalDate,
        zone: ZoneId,
        metabolicMutex: Mutex,
    ): TrialDaySnapshot = com.noop.data.loadExperimentsDayOffMain(context, selectedDate, zone, metabolicMutex)

    fun extractPromotableJournalFindings(
        rows: List<JournalImpactRow>,
        limit: Int = 3,
    ): List<JournalImpactRow> = com.noop.data.extractPromotableJournalFindings(rows, limit)

    fun formatActiveProtocolHeadline(protocol: FrozenTrialProtocol): String =
        com.noop.data.formatActiveProtocolHeadline(protocol)

    fun notice(stored: CheckInStored, zone: ZoneId): String? =
        stored.notice(zone)

    fun mergeVoiceDictationNote(existing: String, transcript: String): String =
        com.noop.data.mergeVoiceDictationNote(existing, transcript)

    fun reduceBehaviourImpact(projection: BehaviourImpactProjection): ReducedBehaviourImpact =
        com.noop.data.reduceBehaviourImpact(projection)

    fun reduceBehaviourImpact(rows: List<JournalImpactRow>): List<ReducedBehaviourImpact> =
        com.noop.data.reduceBehaviourImpact(rows)

    // Boundary-safe GooseRepoHandle overloads so UI presenters and device screens never hold WhoopRepository directly.

    suspend fun readDbStorageMetrics(context: Context, handle: GooseRepoHandle): DbStorageMetrics =
        readDbStorageMetrics(context, handle.repository())

    suspend fun readRepoHrTimed(handle: GooseRepoHandle, deviceId: String, from: Long, to: Long, limit: Int): List<HrTimedRow> =
        readRepoHrTimed(handle.repository(), deviceId, from, to, limit)

    suspend fun readRepoRrTimed(handle: GooseRepoHandle, deviceId: String, from: Long, to: Long, limit: Int): List<RrTimedRow> =
        readRepoRrTimed(handle.repository(), deviceId, from, to, limit)

    suspend fun readLocalBiometricHistoryProvenance(
        context: Context,
        handle: GooseRepoHandle,
        activeStrapId: String,
        recentDays: List<DailyMetric>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): LocalBiometricHistoryProvenance =
        readLocalBiometricHistoryProvenance(context, handle.repository(), activeStrapId, recentDays, zone)

    suspend fun readEcgWorkoutsAndJournal(
        handle: GooseRepoHandle,
        activeStrapId: String,
        minTs: Long,
        maxTs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Pair<List<WorkoutRow>, Map<String, List<JournalEntry>>> =
        readEcgWorkoutsAndJournal(handle.repository(), activeStrapId, minTs, maxTs, zone)

    suspend fun readDataSourceCounts(
        handle: GooseRepoHandle,
        strapId: String,
        whoopDaysCount: Int,
        nowSec: Long,
    ): DataSourceCountsSnapshot =
        readDataSourceCounts(handle.repository(), strapId, whoopDaysCount, nowSec)

    suspend fun loadUnifiedBloodworkSnapshot(
        context: Context,
        handle: GooseRepoHandle,
        activeStrapId: String,
        selectedDate: LocalDate,
    ): JournalResult<BiomarkerCoreBridge.UnifiedBiomarkerSnapshot> =
        loadUnifiedBloodworkSnapshot(context, handle.repository(), activeStrapId, selectedDate)

    suspend fun importBloodworkCsvUri(
        context: Context,
        handle: GooseRepoHandle,
        uri: android.net.Uri,
        generation: Long = bloodworkGeneration(context),
    ): Pair<JournalResult<BiomarkerCoreBridge.UnifiedImportOutcome>?, Boolean> =
        importBloodworkCsvUri(context, handle.repository(), uri, generation)

    suspend fun importBloodworkCsvText(
        context: Context,
        handle: GooseRepoHandle,
        csv: String,
        generation: Long = bloodworkGeneration(context),
    ): JournalResult<BiomarkerCoreBridge.UnifiedImportOutcome> =
        importBloodworkCsvText(context, handle.repository(), csv, generation)

    suspend fun readDataVolumeSnapshot(
        handle: GooseRepoHandle,
        activeStrapId: String,
    ): com.noop.analytics.DataVolume = withContext(Dispatchers.IO) {
        handle.repository().dataVolumeSnapshot(activeStrapId)
    }

    suspend fun exportWhoopCsvZip(
        handle: GooseRepoHandle,
        activeStrapId: String,
        doseCsv: String?,
    ): com.noop.ingest.WhoopCsvExporter.Archive = withContext(Dispatchers.IO) {
        com.noop.ingest.WhoopCsvExporter.exportZip(handle.repository(), activeStrapId, doseCsv)
    }
}

// =============================================================================
// FoodDayProjection / CoreFood.Day -> immutable FoodDayState mappers
// =============================================================================

internal fun foodDayProjectionToState(source: FoodDayProjection): FoodDayState = FoodDayState(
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
    mealTimesSec = source.mealTimesSec,
    fedState = source.fedState,
    traceEpochSec = source.traceEpochSec,
    eatenKcal = source.eatenKcal,
    burnedKcal = source.burnedKcal,
    complete = source.complete,
    undoTokens = source.undoTokens,
    meals = source.meals,
)

internal fun coreFoodDayToState(
    coreDay: CoreFood.Day,
    dayIso: String,
    zone: ZoneId,
    generation: Long = 0L,
    sourceRevision: Long = 0L,
): FoodDayState {
    val sortedMeals = coreDay.meals.sortedBy { meal ->
        meal.entries.maxOfOrNull { it.loggedAt } ?: meal.start
    }
    val mealSummaries = sortedMeals.mapIndexed { idx, meal ->
        val latestTs = meal.entries.maxOfOrNull { it.loggedAt } ?: meal.start
        val kcal = meal.totals["energy_kcal"] ?: meal.entries.sumOf { it.totals["energy_kcal"] ?: 0.0 }
        FoodMealSummary(
            id = "${dayIso}_${meal.kind}_$idx",
            title = meal.kind.uppercase(Locale.US),
            epochSec = latestTs,
            kcal = kcal,
            proteinG = meal.totals["protein_g"],
            carbsG = meal.totals["carbs_g"],
            fatG = meal.totals["fat_g"],
            slot = meal.kind,
        )
    }
    return FoodDayState(
        generation = generation,
        sourceRevision = sourceRevision,
        dayISO = dayIso,
        zoneID = zone.id,
        source = "core",
        missingReasons = emptyList(),
        mealIds = mealSummaries.map { it.id },
        energyKcal = coreDay.totals["energy_kcal"],
        proteinG = coreDay.totals["protein_g"],
        goalKcal = null,
        mealTimesSec = mealSummaries.map { it.epochSec },
        fedState = emptyList(),
        traceEpochSec = emptyList(),
        eatenKcal = emptyList(),
        burnedKcal = emptyList(),
        complete = mealSummaries.isNotEmpty(),
        undoTokens = emptyList(),
        meals = mealSummaries,
    )
}

// =============================================================================
// Immutable CoreReadDayView & JournalEntryView projections (DC-COREDB-2314, 2336)
// =============================================================================

data class CoreReadDayView(
    val day: String,
    val charge: Double?,
    val deepMinutes: Double?,
    val restingHr: Int?,
    val hrv: Double?,
)

internal fun CoreRead.Day.toCoreReadDayView(): CoreReadDayView = CoreReadDayView(
    day = day,
    charge = charge,
    deepMinutes = deepMinutes,
    restingHr = restingHr,
    hrv = hrv,
)

data class JournalEntryView(
    val deviceId: String,
    val day: String,
    val question: String,
    val answeredYes: Boolean,
    val notes: String? = null,
    val numericValue: Double? = null,
)

internal fun JournalEntry.toJournalEntryView(): JournalEntryView = JournalEntryView(
    deviceId = deviceId,
    day = day,
    question = question,
    answeredYes = answeredYes,
    notes = notes,
    numericValue = numericValue,
)

// =============================================================================
// Single Non-UI Check-In, Recurring Defaults & Behaviour Domain Owner (Section 7)
// =============================================================================

internal enum class CheckInPart(val label: String) {
    Caffeine("caffeine"),
    MealTime("meal time"),
    Answers("answers"),
}

internal class CheckInNotWhole(
    saved: List<CheckInPart>,
    notSaved: List<CheckInPart>,
    cause: Exception,
) : SaidRefusal(checkInNotWholeWords(saved, notSaved, cause), cause)

private fun checkInNotWholeWords(
    saved: List<CheckInPart>,
    notSaved: List<CheckInPart>,
    cause: Exception,
): String {
    val failed = notSaved.firstOrNull()
    val why = if (failed == CheckInPart.Answers) {
        journalNotWrittenWords(cause, otherwise = "Try again")
    } else {
        journalNotWrittenWords(cause)
    }
    if (saved.isEmpty()) return doseNotSaved(cause) ?: "Not saved. $why"
    return "${GooseFormatter.savedAndNot(saved.map { it.label }, notSaved.map { it.label })}. $why"
}

internal class CheckInWrite(private val parts: List<CheckInPart>) {
    private val saved = mutableListOf<CheckInPart>()

    suspend fun <T> write(part: CheckInPart, block: suspend () -> T): T = try {
        block().also { saved += part }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        throw CheckInNotWhole(saved.toList(), parts - saved.toSet(), error)
    }
}

typealias CheckInStored = com.noop.readmodel.CheckInStored

internal fun CheckInStored.notice(zone: ZoneId): String? {
    val doses = keptDoses.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "Left as it was on Doses: ") {
        "${it.compoundName} at ${GooseFormatter.time(it.takenAtEpochSec, zone)}"
    }
    val numbers = keptAnswers.mapNotNull { answer ->
        answer.numericValue?.let { GooseFormatter.numberStays(answer.question, it) }
    }
    return (listOfNotNull(doses) + numbers).takeIf { it.isNotEmpty() }?.joinToString(". ")
}

internal fun buildCheckInCaffeineDoseEvent(
    dayKey: String,
    index: Int,
    dose: CaffeineDoseProposal,
    zone: ZoneId = GooseSessionClocks.current().zone,
    nowEpochSec: Long = GooseSessionClocks.current().nowSec(),
): DoseEvent {
    val takenAt = dose.takenAt(nowEpochSec)
    val saidAt = dose.inferredEpochSec
    return DoseEvent(
        id = "journal_caf_${dayKey}_${saidAt}_$index",
        compoundId = Pharmacokinetics.CAFFEINE.id,
        compoundName = dose.label,
        doseMg = dose.totalMg,
        takenAtEpochSec = takenAt,
        halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
        utcOffsetSeconds = captureOffsetSeconds(takenAt, zone),
    )
}

internal fun buildDraftCaffeinePreviewEvents(
    caffeineDoses: List<CaffeineDoseProposal>,
    zone: ZoneId,
    nowEpochSec: Long = GooseSessionClocks.current().nowSec(),
): List<DoseEvent> = caffeineDoses.mapIndexed { idx, d ->
    val takenAt = d.takenAt(nowEpochSec)
    DoseEvent(
        id = "preview_caf_$idx",
        compoundId = Pharmacokinetics.CAFFEINE.id,
        compoundName = d.label,
        doseMg = d.totalMg,
        takenAtEpochSec = takenAt,
        halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
        utcOffsetSeconds = captureOffsetSeconds(takenAt, zone),
    )
}

internal fun List<CaffeineDoseProposal>.toWeigh(): List<WeighedDose> =
    map { WeighedDose(ClinicalCatalog.CAFFEINE, DoseQuantity(it.totalMg, DoseUnit.MG)) }

internal suspend fun BiohackStore.saveCheckInCaffeine(
    events: List<DoseEvent>,
    formId: String,
    zone: ZoneId,
): List<DoseEvent> {
    if (events.isEmpty()) return emptyList()
    val sent = events.joinToString("|") { event ->
        listOf(event.id, event.takenAtEpochSec, event.doseMg, event.compoundName).joinToString(":")
    }
    val requestId = formId + "_" + UUID.nameUUIDFromBytes(sent.toByteArray(Charsets.UTF_8))
    val doses = events.map { event ->
        StackDose(
            CoreBiohack.DoseDraftWire(
                requestId = event.id,
                compoundId = event.compoundId,
                compoundName = event.compoundName,
                amount = CoreBiohack.DoseAmountDraftWire.Known(event.doseMg, DoseUnit.MG.name),
                route = event.route.name,
                formulation = event.formulation.name,
                fedState = event.fedState.name,
                whenDraft = CoreBiohack.DoseWhenDraftWire.At(event.takenAtEpochSec),
                zoneId = zone.id,
            ),
            doseId = event.id,
        )
    }
    val kept = saveAsStack(doses, requestId, zone).keptDoseIds.toSet()
    return events.filter { it.id in kept }
}

internal suspend fun applySerializedMetabolicMutation(
    mutex: Mutex,
    readLatest: suspend () -> MetabolicDayLog,
    writeUpdated: suspend (MetabolicDayLog) -> Unit,
    transform: (MetabolicDayLog) -> MetabolicDayLog,
): MetabolicDayLog = mutex.withLock {
    val current = readLatest()
    val updated = transform(current)
    writeUpdated(updated)
    updated
}

internal fun applyMetabolicConfounderToggle(
    log: MetabolicDayLog,
    confounder: ConfounderType,
): MetabolicDayLog {
    val next = if (confounder in log.confounders) log.confounders - confounder else log.confounders + confounder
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

internal fun checkInRows(
    dayKey: String,
    proposals: List<JournalProposal>,
    note: String?,
    words: (String?) -> String? = { it },
): List<JournalEntry> = proposals.map {
    JournalEntry(
        deviceId = JOURNAL_DEVICE_ID,
        day = dayKey,
        question = it.canonical,
        answeredYes = it.answeredYes,
        notes = words(it.noteSnippet),
        numericValue = it.numericValue,
    )
} + listOfNotNull(
    note?.trim()?.takeIf { it.isNotEmpty() }?.let {
        JournalEntry(JOURNAL_DEVICE_ID, dayKey, DAILY_NOTE_CANONICAL, true, notes = words(it))
    },
)

internal suspend fun storeCheckIn(
    context: Context,
    store: CoreUserInputs,
    dayKey: String,
    rows: List<JournalEntry>,
    caffeine: List<DoseEvent>,
    mealTiming: MealTimingProposal?,
    metabolicMutex: Mutex,
    formId: String,
    zone: ZoneId,
): CheckInStored {
    if (GooseStoreGateway.isSampleMode(context)) throw SaidRefusal("Sample Mode: journal writes are disabled.")
    require(rows.all { it.deviceId == JOURNAL_DEVICE_ID && it.day == dayKey })
    val checkIn = CheckInWrite(
        listOfNotNull(
            CheckInPart.Caffeine.takeIf { caffeine.isNotEmpty() },
            CheckInPart.MealTime.takeIf { mealTiming != null },
            CheckInPart.Answers.takeIf { rows.isNotEmpty() },
        ),
    )
    val keptDoses = if (caffeine.isEmpty()) {
        emptyList()
    } else {
        checkIn.write(CheckInPart.Caffeine) {
            BiohackStoreProvider.openOrShut(context).saveCheckInCaffeine(caffeine, formId, zone)
        }
    }
    if (mealTiming != null) {
        checkIn.write(CheckInPart.MealTime) {
            val biohackStore = BiohackStoreProvider.openOrShut(context)
            applySerializedMetabolicMutation(
                mutex = metabolicMutex,
                readLatest = { biohackStore.metabolicLog(dayKey) ?: MetabolicDayLog(date = dayKey) },
                writeUpdated = { updated -> biohackStore.saveMetabolicLog(updated) },
                transform = { current ->
                    current.copy(
                        lastMealEpochSec = mealTiming.inferredEpochSec,
                        confounders = when {
                            mealTiming.countsAsConfounder -> current.confounders + ConfounderType.LATE_MEAL
                            mealTiming.classification == null -> current.confounders
                            else -> current.confounders - ConfounderType.LATE_MEAL
                        },
                    )
                },
            )
        }
    }
    val keptAnswers = if (rows.isEmpty()) emptyList() else checkIn.write(CheckInPart.Answers) { store.writeJournal(rows) }
    val written = rows.size + (caffeine.size - keptDoses.size) + (if (mealTiming != null) 1 else 0)
    return CheckInStored(
        written,
        keptDoses.map { com.noop.readmodel.CheckInStored.KeptDose(it.compoundName, it.takenAtEpochSec) },
        keptAnswers.map { com.noop.readmodel.CheckInStored.KeptAnswer(it.question, it.numericValue) },
    )
}

internal suspend fun saveCheckInDraft(
    context: Context,
    store: CoreUserInputs,
    dayKey: String,
    confirmedProposals: List<JournalProposal>,
    caffeineDoses: List<CaffeineDoseProposal>,
    mealTiming: MealTimingProposal?,
    dailyNoteText: String?,
    saveDailyNote: Boolean,
    metabolicMutex: Mutex,
    zone: ZoneId = GooseSessionClocks.current().zone,
    formId: String = "checkin_${UUID.randomUUID()}",
): kotlin.Result<CheckInStored> = withContext(Dispatchers.IO) {
    if (GooseStoreGateway.isSampleMode(context)) {
        return@withContext kotlin.Result.failure(SaidRefusal("Sample Mode: journal writes are disabled."))
    }
    runCatchingCancellable {
        CoreRead.open(context)
        storeCheckIn(
            context = context,
            store = store,
            dayKey = dayKey,
            rows = checkInRows(dayKey, confirmedProposals, dailyNoteText.takeIf { saveDailyNote }),
            caffeine = caffeineDoses.mapIndexed { idx, dose -> buildCheckInCaffeineDoseEvent(dayKey, idx, dose, zone) },
            mealTiming = mealTiming,
            metabolicMutex = metabolicMutex,
            formId = formId,
            zone = zone,
        )
    }
}

internal suspend fun loadExperimentsDayOffMain(
    context: Context,
    selectedDate: LocalDate,
    zone: ZoneId,
    metabolicMutex: Mutex,
): TrialDaySnapshot = ToolsAndMorePresenter.loadExperimentsDay(context, selectedDate, zone, metabolicMutex)

// =============================================================================
// Recurring Defaults, Pinned Check-In Day & Bedtime Caffeine Reader
// =============================================================================

internal object JournalRecurringDefaults {
    private const val KEY = "noop.journalRecurringDefaults.v1"

    fun load(context: Context): Map<String, Boolean> {
        val raw = NoopPrefs.of(context).all[KEY] as? String ?: return emptyMap()
        val json = try {
            JSONObject(raw)
        } catch (_: JSONException) {
            return emptyMap()
        }
        return buildMap {
            for (key in json.keys()) {
                (json.opt(key) as? Boolean)?.let { put(normJournalKey(key), it) }
            }
        }
    }

    fun set(context: Context, question: String, answer: Boolean?): Map<String, Boolean> {
        val values = load(context).toMutableMap()
        val key = normJournalKey(question)
        if (answer == null) values.remove(key) else values[key] = answer
        val json = JSONObject()
        values.forEach { (id, value) -> json.put(id, value) }
        NoopPrefs.of(context).edit().putString(KEY, json.toString()).apply()
        return values
    }

    fun pending(
        defaults: Map<String, Boolean>,
        visible: List<JournalCatalogItem>,
        answered: Collection<String>,
    ): Map<String, Boolean> {
        val existing = answered.mapTo(HashSet(), ::normJournalKey)
        return buildMap {
            for (item in visible) {
                val key = normJournalKey(item.canonical)
                if (!item.hidden && item.kind == JournalKind.Bool && existing.none(item::matches)) {
                    defaults[key]?.let { put(item.canonical, it) }
                }
            }
        }
    }
}

internal data class JournalAnswer(val yes: Boolean, val numericValue: Double? = null)

internal class JournalCheckInDay(
    private val day: String,
    private val read: suspend (String) -> Map<String, JournalAnswer>,
    private val write: suspend JournalWriteScope.(String, String, Boolean?) -> Unit,
    private val insert: suspend JournalWriteScope.(String, JournalCatalogItem, Boolean) -> Unit = { d, item, value ->
        write(d, item.canonical, value)
    },
) {
    data class Snapshot(val answers: Map<String, JournalAnswer>, val writeFailed: Boolean)

    suspend fun answers(): Map<String, JournalAnswer> = read(day)

    inner class Edit internal constructor(private val scope: JournalWriteScope) {
        suspend fun setBooleanAnswer(question: String, value: Boolean?, catalog: List<JournalCatalogItem>) {
            val key = normJournalKey(question)
            val matched = catalog.firstOrNull { item -> item.matches(key) }
                ?: throw IllegalArgumentException("Unknown journal question: $question")
            if (matched.hidden || matched.kind != JournalKind.Bool) return
            val existing = answers().entries.firstOrNull { matched.matches(normJournalKey(it.key)) }
            if (existing?.value?.numericValue != null) return
            scope.write(day, existing?.key ?: matched.canonical, value)
        }

        suspend fun applyDefaults(
            requested: Map<String, Boolean>,
            currentDefaults: Map<String, Boolean>,
            currentCatalog: List<JournalCatalogItem>,
        ) {
            val current = JournalRecurringDefaults.pending(currentDefaults, currentCatalog, emptyList())
            for ((question, value) in requested) {
                if (current[question] != value) continue
                val item = currentCatalog.first { it.canonical == question }
                if (answers().keys.none { item.matches(normJournalKey(it)) }) {
                    scope.insert(day, item, value)
                }
            }
        }
    }

    suspend fun update(operation: suspend Edit.() -> Unit): Snapshot = CoreUserInputs.withJournalWriteLock { scope ->
        val failed = try {
            Edit(scope).operation()
            false
        } catch (e: CorruptJournalCatalog) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            true
        }
        Snapshot(answers(), failed)
    }
}

internal sealed interface JournalCheckInState {
    data object Loading : JournalCheckInState
    data class Ready(val snapshot: JournalCheckInDay.Snapshot, val catalog: List<JournalCatalogItem>) : JournalCheckInState
    data class Failed(val message: String) : JournalCheckInState

    companion object {
        suspend fun load(read: suspend () -> Ready): JournalCheckInState = try {
            read()
        } catch (_: CorruptJournalCatalog) {
            Failed("Saved journal catalog is unreadable.")
        } catch (e: CoreUserInputs.RestartRequired) {
            Failed(e.message.orEmpty())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Failed("Couldn\u2019t load this day.")
        }
    }
}

internal sealed interface CaffeineRead {
    data class Ready(
        val residualMgAtBedtime: Double?,
        val riskTier: CaffeineRiskTier?,
        val totalDailyMg: Double? = null,
        val leftOut: String? = null,
    ) : CaffeineRead
    data object Unavailable : CaffeineRead
}

internal suspend fun readCaffeineAtBedtime(
    context: Context,
    day: LocalDate,
    zone: ZoneId,
    bedtimeEpochSec: Long?,
    extraDoses: List<DoseEvent>,
): CaffeineRead? {
    if (bedtimeEpochSec == null) return null
    return withContext(Dispatchers.IO) {
        runCatchingCancellable<CaffeineRead> {
            val fixture = if (GooseStoreGateway.isSampleMode(context)) {
                GooseSampleSandbox.fixtureFor(context, day, zone)
            } else {
                null
            }
            if (fixture != null) {
                val snap = PkSnapshotLoader(fixture.biohackStore, SamplePkTelemetrySource(fixture), Dispatchers.IO)
                    .load24hSnapshot(day, zone, extraDoses = extraDoses)
                val base = snap.caffeineBedtime?.base ?: PkCoreAdapter.zeroCaffeineAtBedtime(bedtimeEpochSec)
                CaffeineRead.Ready(base.residualMgAtBedtime, base.riskTier, base.totalDailyMg)
            } else {
                val nowEpochSec = GooseSessionClocks.current().nowSec()
                val answer = CoreBiohack.caffeineAtBedtime(
                    CoreBiohack.CaffeineAtBedtimeArgs(
                        dbPath = CoreBiohack.defaultDbPath(context),
                        zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowEpochSec)),
                        nowEpochSec = nowEpochSec,
                        bedtimeEpochSec = bedtimeEpochSec,
                        extraDoses = extraDoses.map { CoreGooseWire.DoseRecord.of(it.toPkDoseInput(), it.externalRefId) },
                    ),
                )
                val ready = CaffeineRead.Ready(
                    answer.residualMgAtBedtime,
                    answer.riskTier,
                    answer.totalDailyMg,
                    answer.dosesLeftOut?.text,
                )
                if (ready.residualMgAtBedtime == null && ready.totalDailyMg == null && ready.leftOut == null) {
                    CaffeineRead.Unavailable
                } else {
                    ready
                }
            }
        }.getOrElse { CaffeineRead.Unavailable }
    }
}

// =============================================================================
// Check-In Proposals, Alias Index, Impact Disclosure & Trial Protocol Guidance
// =============================================================================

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

internal fun filterStructuredJournalCatalog(catalog: List<JournalCatalogItem>): List<JournalCatalogItem> =
    catalog.filterNot { isDailyNoteQuestion(it.canonical) }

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

internal data class EditableJournalProposal(
    val proposal: JournalProposal,
    val answeredYes: Boolean,
    val removed: Boolean = false,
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

sealed interface ReducedBehaviourImpact {
    val canonical: String
    val displayName: String
    val outcome: String

    data class Ranked(
        override val canonical: String,
        override val displayName: String,
        override val outcome: String,
        val effectDelta: Double,
        val ciLow: Double,
        val ciHigh: Double,
        val excludesZero: Boolean,
        val fdrSignificant: Boolean,
        val nYes: Int,
        val nNo: Int,
        val lagLabel: String,
        val isPositiveForOutcome: Boolean,
        val balanceBadge: String? = null,
        val correction: String? = null,
        val leftOut: Int = 0,
    ) : ReducedBehaviourImpact

    data class Building(
        override val canonical: String,
        override val displayName: String,
        override val outcome: String,
        val minGroupCount: Int,
        val target: Int = JournalImpactEngine.MIN_GROUP_SIZE,
    ) : ReducedBehaviourImpact
}

internal data class JournalImpactTieredPartition(
    val verifiedSignals: List<ReducedBehaviourImpact.Ranked>,
    val noClearEffect: List<ReducedBehaviourImpact.Ranked>,
    val building: List<ReducedBehaviourImpact.Building>,
)

internal fun isImpactPositiveFavorable(outcome: String, delta: Double): Boolean {
    val lower = outcome.lowercase(Locale.US)
    val lowerIsBetter = lower.contains("rhr") || lower.contains("resting")
    return if (lowerIsBetter) delta < 0.0 else delta > 0.0
}

internal fun formatImpactLagLabel(lagDays: Int): String = when (lagDays) {
    0 -> "same day"
    1 -> "next morning"
    else -> "+${lagDays}d lag"
}

internal fun formatImpactCorrection(adjustedP: Double?, significant: Boolean): String? = adjustedP?.let { adjusted ->
    val verdict = if (significant) "passes" else "does not pass"
    val value = String.format(Locale.US, "%.3g", adjusted)
    "Multiple-check correction $verdict \u00B7 adjusted p = $value"
}

internal fun formatImpactBalanceBadge(row: JournalImpactRow): String? {
    val driver = row.balance.driver ?: return null
    val direction = if (driver.smd!! > 0) "higher" else "lower"
    return "Yes days had $direction ${driver.covariate.label} \u00B7 observational"
}

internal fun reduceBehaviourImpact(projection: BehaviourImpactProjection): ReducedBehaviourImpact {
    val minN = minOf(projection.exposed, projection.comparison)
    val delta = projection.effect
    val lo = projection.lower
    val hi = projection.upper
    val adjustedP = projection.adjustedP
    val disclosure = projection.disclosure
    val outcomeName = projection.outcome
    return if (minN >= JournalImpactEngine.MIN_GROUP_SIZE && delta != null && lo != null && hi != null) {
        val excludesZero = lo > 0.0 || hi < 0.0
        val sig = disclosure == "verified"
        ReducedBehaviourImpact.Ranked(
            canonical = projection.questionId,
            displayName = projection.questionId,
            outcome = outcomeName,
            effectDelta = delta,
            ciLow = lo,
            ciHigh = hi,
            excludesZero = excludesZero,
            fdrSignificant = sig,
            nYes = projection.exposed,
            nNo = projection.comparison,
            lagLabel = formatImpactLagLabel(projection.lagDays),
            isPositiveForOutcome = isImpactPositiveFavorable(outcomeName, delta),
            correction = formatImpactCorrection(adjustedP, sig),
            leftOut = projection.excluded,
        )
    } else {
        ReducedBehaviourImpact.Building(
            canonical = projection.questionId,
            displayName = projection.questionId,
            outcome = outcomeName,
            minGroupCount = minN.coerceIn(0, JournalImpactEngine.MIN_GROUP_SIZE - 1),
            target = JournalImpactEngine.MIN_GROUP_SIZE,
        )
    }
}

internal fun reduceBehaviourImpact(rows: List<JournalImpactRow>): List<ReducedBehaviourImpact> = rows.mapNotNull { row ->
    val minN = minOf(row.nYes, row.nNo)
    when (row.status) {
        is JournalImpactStatus.Ranked -> {
            val delta = row.effectDelta ?: return@mapNotNull null
            val lo = row.ciLow ?: return@mapNotNull null
            val hi = row.ciHigh ?: return@mapNotNull null
            if (minN < JournalImpactEngine.MIN_GROUP_SIZE) return@mapNotNull null
            ReducedBehaviourImpact.Ranked(
                canonical = row.canonical,
                displayName = row.displayName,
                outcome = row.outcome,
                effectDelta = delta,
                ciLow = lo,
                ciHigh = hi,
                excludesZero = row.excludesZero,
                fdrSignificant = row.fdrSignificant,
                nYes = row.nYes,
                nNo = row.nNo,
                lagLabel = formatImpactLagLabel(row.lagDays),
                isPositiveForOutcome = isImpactPositiveFavorable(row.outcome, delta),
                balanceBadge = formatImpactBalanceBadge(row),
                correction = formatImpactCorrection(row.adjustedP, row.byRejected),
                leftOut = row.feverDaysExcluded,
            )
        }
        is JournalImpactStatus.Building -> {
            if (minN <= 0) return@mapNotNull null
            ReducedBehaviourImpact.Building(
                canonical = row.canonical,
                displayName = row.displayName,
                outcome = row.outcome,
                minGroupCount = minN.coerceIn(1, JournalImpactEngine.MIN_GROUP_SIZE - 1),
                target = JournalImpactEngine.MIN_GROUP_SIZE,
            )
        }
    }
}

internal fun partitionJournalImpactTiers(
    items: List<ReducedBehaviourImpact>,
    outcomeFilter: JournalImpactOutcomeFilter = JournalImpactOutcomeFilter.ALL,
): JournalImpactTieredPartition {
    val ranked = items.filterIsInstance<ReducedBehaviourImpact.Ranked>().filter { outcomeFilter.matches(it.outcome) }
    val verified = ranked
        .filter { it.fdrSignificant && it.excludesZero }
        .sortedWith(
            compareByDescending<ReducedBehaviourImpact.Ranked> { abs(it.effectDelta) }
                .thenBy { it.displayName.lowercase(Locale.US) }
                .thenBy { it.outcome.lowercase(Locale.US) },
        )
    val noClear = ranked
        .filter { !it.fdrSignificant || !it.excludesZero }
        .sortedWith(
            compareByDescending<ReducedBehaviourImpact.Ranked> { abs(it.effectDelta) }
                .thenBy { it.displayName.lowercase(Locale.US) }
                .thenBy { it.outcome.lowercase(Locale.US) },
        )
    val building = items
        .filterIsInstance<ReducedBehaviourImpact.Building>()
        .filter { outcomeFilter.matches(it.outcome) }
        .sortedWith(
            compareByDescending<ReducedBehaviourImpact.Building> { it.minGroupCount }
                .thenBy { it.displayName.lowercase(Locale.US) }
                .thenBy { it.outcome.lowercase(Locale.US) },
        )
    return JournalImpactTieredPartition(
        verifiedSignals = verified,
        noClearEffect = noClear,
        building = building,
    )
}

internal fun formatImpactDeltaWithUnit(outcome: String, delta: Double): String =
    String.format(Locale.US, "%+.1f%s", delta, impactOutcomeUnit(outcome))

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

internal fun resolveJournalSpellings(
    rows: List<JournalEntry>,
    catalog: List<JournalCatalogItem> = emptyList(),
): List<JournalEntry> {
    val aliases = catalog.flatMap { item ->
        item.aliases.mapIndexed { index, alias -> normJournalKey(alias) to (normJournalKey(item.canonical) to index + 1) }
    }.toMap()
    val winners = LinkedHashMap<Pair<String, String>, JournalEntry>()
    val ranks = mutableMapOf<Pair<String, String>, Int>()
    for (entry in rows) {
        val question = normJournalKey(entry.question)
        val alias = aliases[question]
        val key = entry.day to (alias?.first ?: question)
        val rank = alias?.second ?: 0
        val held = winners[key]
        val native = entry.deviceId == JOURNAL_DEVICE_ID
        if (held == null || (native && held.deviceId != JOURNAL_DEVICE_ID) ||
            (native == (held.deviceId == JOURNAL_DEVICE_ID) && rank <= ranks.getValue(key))
        ) {
            winners[key] = entry
            ranks[key] = rank
        }
    }
    return winners.values.toList()
}

internal fun countIsYes(value: Double): Boolean = value > 0.0

internal fun toImpactBehaviorRows(
    entries: List<JournalEntry>,
    catalog: List<JournalCatalogItem> = emptyList(),
): List<JournalBehaviorRow> = resolveJournalSpellings(entries, catalog)
    .filterNot { isDailyNoteQuestion(it.question) }
    .mapNotNull { entry ->
        runCatchingCancellable { LocalDate.parse(entry.day) }.getOrNull()?.let { date ->
            val yes = entry.answeredYes && entry.numericValue?.let(::countIsYes) != false
            JournalBehaviorRow(date, normJournalKey(entry.question), yes, entry.question.trim())
        }
    }

internal data class JournalImpactRevision(
    val anchor: LocalDate,
    val strap: String,
    val scope: CoreReaderScope,
    val revision: Long,
    val zone: ZoneId,
    val scopeGeneration: Long,
) {
    companion object {
        suspend fun capture(anchor: LocalDate, strap: String): JournalImpactRevision = withContext(Dispatchers.IO) {
            val snapshot = CoreRuntime.readerScopeSnapshot()
            JournalImpactRevision(anchor, strap, snapshot.scope, snapshot.revision, ZoneId.systemDefault(), snapshot.generation)
        }
    }

    fun matches(current: JournalImpactRevision): Boolean =
        strap.isNotBlank() && strap == scope.activeDeviceId && this == current

    suspend fun evaluateIfCurrent(
        current: suspend () -> JournalImpactRevision,
        load: suspend () -> GooseJournalImpactInputs,
    ): JournalImpactEvaluation? {
        if (!matches(current())) return null
        val inputs = load()
        if (!matches(current())) return null
        return JournalImpactEvaluation(this, inputs).takeIf { matches(current()) }
    }
}

internal class JournalImpactEvaluation(
    val key: JournalImpactRevision,
    val inputs: GooseJournalImpactInputs,
) {
    val rows: List<JournalImpactRow> = inputs.evaluate()
    val items: List<ReducedBehaviourImpact> = reduceBehaviourImpact(rows)
}

internal class JournalImpactSelection {
    data class Evidence(
        val evaluation: JournalImpactEvaluation,
        val row: JournalImpactRow,
        val id: String = UUID.randomUUID().toString(),
    )

    private val selections = LinkedHashMap<String, Evidence>()

    fun evidence(id: String?, current: JournalImpactRevision): Evidence? = selections[id]?.takeIf {
        val key = it.evaluation.key
        key.strap == current.strap &&
            key.scope == current.scope &&
            key.scopeGeneration == current.scopeGeneration &&
            key.zone == current.zone
    }

    fun select(
        evaluation: JournalImpactEvaluation,
        current: JournalImpactRevision,
        canonical: String,
        outcome: String,
    ): String? {
        if (!evaluation.key.matches(current)) return null
        val row = evaluation.rows.single { it.canonical == canonical && it.outcome == outcome }
        val evidence = Evidence(evaluation, row)
        selections[evidence.id] = evidence
        if (selections.size > 16) selections.remove(selections.keys.first())
        return evidence.id
    }
}

internal data class GooseJournalImpactInputs(
    val outcomes: Map<String, Map<LocalDate, Double>>,
    val behaviorRows: List<JournalBehaviorRow>,
    val feverDays: Set<LocalDate>,
    val covariates: Map<JournalCovariate, Map<LocalDate, Double>>,
) {
    fun evaluate(): List<JournalImpactRow> =
        JournalImpactEngine.evaluate(outcomes, behaviorRows, feverDays, covariates = covariates, followingNightOnly = true)

    fun observations(
        row: JournalImpactRow?,
        canonical: String,
        outcome: String,
    ): JournalImpactEngine.ObservationSet =
        JournalImpactEngine.extractObservations(
            outcomes[outcome].orEmpty(),
            behaviorRows,
            canonical,
            outcome,
            row?.lagDays ?: 1,
            feverDays,
        )

    companion object {
        fun rangeStart(anchor: LocalDate): LocalDate = anchor.minusDays(364)

        fun build(
            anchor: LocalDate,
            rows: List<JournalBehaviorRow>,
            fever: Set<LocalDate>,
            read: (CoreRead.Metric, LocalDate, LocalDate) -> Map<LocalDate, Double>,
        ): GooseJournalImpactInputs {
            val start = rangeStart(anchor)
            val prior = start.minusDays(1)
            val hrv = read(CoreRead.Metric.Hrv, prior, anchor)
            val sleep = read(CoreRead.Metric.SleepMinutes, prior, anchor)
            val rhr = read(CoreRead.Metric.RestingHr, prior, anchor)
            val outcomes = mapOf(
                "Recovery %" to read(CoreRead.Metric.Charge, start, anchor),
                "HRV (ms)" to hrv.filterKeys { it >= start },
                "Sleep (min)" to sleep.filterKeys { it >= start },
                "Resting HR" to rhr.filterKeys { it >= start },
            )
            val filteredRows = rows.filterNot {
                isDailyNoteQuestion(it.canonical) || isDailyNoteQuestion(it.displayName)
            }
            return GooseJournalImpactInputs(
                outcomes = outcomes,
                behaviorRows = filteredRows,
                feverDays = fever,
                covariates = mapOf(
                    JournalCovariate.Hrv to hrv,
                    JournalCovariate.SleepMinutes to sleep,
                    JournalCovariate.RestingHr to rhr,
                ),
            )
        }
    }
}

internal data class JournalDisclosurePolicy(
    val isRanked: Boolean,
    val allowDistribution: Boolean,
    val showResidualReadout: Boolean,
    val effectiveView: JournalCohortView,
) {
    companion object {
        fun resolve(
            row: JournalImpactRow?,
            obsSet: JournalImpactEngine.ObservationSet,
            requestedView: JournalCohortView,
        ): JournalDisclosurePolicy {
            val minGroup = minOf(obsSet.nYes, obsSet.nNo)
            val ranked = row?.status == JournalImpactStatus.Ranked &&
                row.effectDelta != null &&
                minGroup >= JournalImpactEngine.MIN_GROUP_SIZE
            return if (ranked) {
                JournalDisclosurePolicy(
                    isRanked = true,
                    allowDistribution = true,
                    showResidualReadout = true,
                    effectiveView = requestedView,
                )
            } else {
                JournalDisclosurePolicy(
                    isRanked = false,
                    allowDistribution = false,
                    showResidualReadout = false,
                    effectiveView = JournalCohortView.TIMELINE,
                )
            }
        }
    }
}

internal data class JournalTimelineDays(
    val window: DayWindow,
    val observations: List<JournalImpactEngine.ObservationPoint>,
    val observationByDayIndex: Map<Int, JournalImpactEngine.ObservationPoint>,
    val contiguousDayIndexSegments: List<List<Int>>,
) {
    val canonicalCount: Int get() = window.dayCount

    fun dayForIndex(index: Int): LocalDate = window.start.plusDays(index.toLong())

    fun xFractionForDayIndex(index: Int): Double {
        val n = window.dayCount.coerceAtLeast(1).toDouble()
        return ((index.toDouble() + 0.5) / n).coerceIn(0.0, 1.0)
    }

    fun hitAtX(plot: PlotX, x: Double): ChartHit {
        val u = plot.uForX(x) ?: return ChartHit.OutsidePlot
        val n = window.dayCount
        if (n <= 0) return ChartHit.OutsidePlot
        val idx = floor(u * n.toDouble()).toInt().coerceIn(0, n - 1)
        return hitAtCanonicalIndex(idx) ?: ChartHit.OutsidePlot
    }

    fun hitAtCanonicalIndex(index: Int): ChartHit? {
        if (index < 0 || index >= window.dayCount) return null
        val day = dayForIndex(index)
        val obs = observationByDayIndex[index]
        val state = if (obs != null && obs.rawValue.isFinite()) ValueState.Measured(obs.rawValue) else ValueState.Missing
        return ChartHit.DayCell(day = day, canonicalIndex = index, state = state)
    }

    companion object {
        fun build(rawObservations: List<JournalImpactEngine.ObservationPoint>): JournalTimelineDays? {
            val sorted = rawObservations.filter { it.rawValue.isFinite() }.sortedBy { it.outcomeDate }
            if (sorted.isEmpty()) return null
            val start = sorted.first().outcomeDate
            val endExcl = sorted.last().outcomeDate.plusDays(1)
            val window = DayWindow(start, endExcl)
            val byIdx = LinkedHashMap<Int, JournalImpactEngine.ObservationPoint>(sorted.size)
            for (o in sorted) {
                val idx = ChronoUnit.DAYS.between(start, o.outcomeDate).toInt()
                byIdx[idx] = o
            }
            val segments = ArrayList<MutableList<Int>>()
            var cur: MutableList<Int>? = null
            for (idx in byIdx.keys.sorted()) {
                val existing = cur
                if (existing == null) {
                    cur = mutableListOf(idx)
                } else if (idx == existing.last() + 1) {
                    existing.add(idx)
                } else {
                    segments.add(existing)
                    cur = mutableListOf(idx)
                }
            }
            cur?.let { segments.add(it) }
            return JournalTimelineDays(
                window = window,
                observations = sorted,
                observationByDayIndex = byIdx,
                contiguousDayIndexSegments = segments,
            )
        }
    }
}

internal data class QuartileStats(
    val q25: Double,
    val median: Double,
    val q75: Double,
)

internal fun computeQuartileStats(values: List<Double>): QuartileStats? {
    val (q25, med, q75) = GooseSeriesStats.quartiles(values) ?: return null
    return QuartileStats(q25 = q25, median = med, q75 = q75)
}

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
        } ?: ClinicalCatalog.findByIdOrAlias(norm)
            ?: ClinicalCatalog.findByIdOrAlias(snake)
            ?: ClinicalCatalog.ALL.firstOrNull { spec ->
                spec.name.equals(raw, ignoreCase = true) ||
                    (raw.length >= 4 && spec.name.startsWith(raw, ignoreCase = true)) ||
                    (norm == "mg l-threonate" && spec.id == "magnesium_l_threonate")
            }
    }

    val overrideHalfLife = matched?.id?.let { id ->
        overrides[id]?.overrideHalfLifeHours
            ?: overrides.entries.firstOrNull { it.key.equals(id, ignoreCase = true) }?.value?.overrideHalfLifeHours
    }
    val advice = PkTrialProtocolAdvice.advise(
        compoundId = matched?.id ?: raw,
        customSpec = matched,
        overrideHalfLifeHours = overrideHalfLife,
        defaultWashoutDays = defaultWashoutDays,
    )
    val suggestedWashout = advice.recommendedWashoutDays.coerceAtLeast(1)
    val suggestedActive = maxOf(14, advice.steadyStateRampDays ?: 14)
    val ssRamp = advice.steadyStateRampDays
    val summaryBadge = when {
        ssRamp != null && ssRamp >= 14 -> "SS ~${(ssRamp + 3) / 7} wks \u00B7 Washout ${suggestedWashout}d"
        ssRamp != null -> "SS ${ssRamp}d \u00B7 Washout ${suggestedWashout}d"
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
        "Tissue saturation ramp \u00B7 ~${remaining}d to saturation ($observed/${rampDays}d)"
    } else {
        "Steady-state ramp \u00B7 ~${remaining}d to 95% SS ($observed/${rampDays}d)"
    }
}

internal fun extractPromotableJournalFindings(
    rows: List<JournalImpactRow>,
    limit: Int = 3,
): List<JournalImpactRow> = rows
    .filter {
        it.status == JournalImpactStatus.Ranked &&
            it.lagDays == 1 &&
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

internal fun formatActiveProtocolHeadline(protocol: FrozenTrialProtocol): String =
    if (protocol.hasDose) "${protocol.compound} \u00B7 ${GooseFormatter.amount(protocol.doseMg, protocol.doseUnit).text}" else protocol.compound

internal fun extractMeasuredPrimaryMetric(
    day: CoreReadDayView?,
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

internal fun extractMeasuredPrimaryMetric(
    day: CoreRead.Day?,
    metric: PrimaryMetric?,
): Double? = extractMeasuredPrimaryMetric(day?.toCoreReadDayView(), metric)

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
