package com.noop.ui.presenter

import com.noop.domain.GooseSessionClocks
import com.noop.biohack.DaysNotLoaded
import com.noop.biohack.captureWindowSec
import android.content.Context
import android.net.Uri
import com.noop.CrashCapture
import com.noop.analytics.LabBookProjection
import com.noop.biohack.BiohackTrialStoreOps
import com.noop.biohack.BiomarkerCoreBridge
import com.noop.biohack.BiomarkerCoreBridge.ImportStatus
import com.noop.biohack.BiomarkerCoreBridge.MirrorStatus
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.ConfounderType
import com.noop.biohack.DailyTrialObservation
import com.noop.biohack.EffectDirection
import com.noop.biohack.JournalCovariate
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.JournalResult
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.Nof1ProtocolEngine
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.ProtocolState
import com.noop.biohack.TrialRecord
import com.noop.biohack.PrimaryMetric
import com.noop.ble.SourceIdentity
import com.noop.ble.ledger.LinkDeviceKey
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.data.CoreReadDayView
import com.noop.data.DataSourceCountsSnapshot
import com.noop.data.DbStorageMetrics
import com.noop.data.DeviceStatus
import com.noop.data.ToolsAndMoreStore
import com.noop.data.applySerializedMetabolicMutation
import com.noop.data.coreFoodDayToState
import com.noop.data.extractMeasuredPrimaryMetric
import com.noop.data.extractPromotableJournalFindings
import com.noop.data.formatActiveProtocolHeadline
import com.noop.data.formatTrialDoseMgLabel
import com.noop.data.toCoreReadDayView
import com.noop.domain.isPairedStrap
import com.noop.biohack.DoseEvent
import com.noop.biohack.EvidenceEntry
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.StackCompound
import com.noop.biohack.TrialActivationResult
import com.noop.readmodel.FailureReason
import com.noop.readmodel.FoodDayState
import com.noop.readmodel.LoadState
import com.noop.readmodel.TrialsState
import com.noop.ui.AppViewModel
import com.noop.ui.biohack.BiomarkerWearableDrawPairing
import com.noop.ui.biohack.UnitSafeBiomarkerDisplay
import com.noop.ui.biohack.extractCanonicalMarkerReadings
import com.noop.ui.biohack.pairMarkerDrawsToWearableTrails
import com.noop.ui.device.MoreReads
import com.noop.ui.device.StrapCharge
import com.noop.ui.device.StrapReads
import com.noop.ui.device.damagedStrapRecords
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.TodayAnswer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Presentation coordinator for M5 screens (`More`, `Settings`, `StrapHub`, `DataSources`, `Diagnostics`,
 * `BackupExport`, `EcgArchive`/`Viewer`, `Bloodwork`, `Experiments`), isolating `com.noop.ui` from
 * direct database, SQLite, and repository APIs.
 */
internal object ToolsAndMorePresenter {

    /** How things stand on the pages behind More. Each has its own answer: a read that failed is not one that found nothing. */
    suspend fun loadMore(context: Context, viewModel: AppViewModel, today: LocalDate): MoreReads = coroutineScope {
        val ecg = async { ask { checkNotNull(viewModel.ble.claspEcg.readings()).size } }
        val healthspan = async { ask { checkNotNull(ToolsAndMoreStore.readHealthspan(context)).weeks.lastOrNull()?.age } }
        val lastDraw = async {
            ask {
                checkNotNull(loadBloodworkSnapshot(context, viewModel, today).orNull()).panels
                    .filter { it.readings.isNotEmpty() }.mapNotNull { DayKey.parseOrNull(it.date) }.maxOrNull()
            }
        }
        val trials = async {
            ask {
                // One that was written down and not begun has no reading yet.
                val open = checkNotNull(ToolsAndMoreStore.readTrials(context).orNull()).filter { !it.state.isTerminal }
                val later = open.count { it.state == ProtocolState.HYPOTHESIS }
                MoreReads.Trials(running = open.size - later, startingLater = later)
            }
        }
        val crash = async { ask { CrashCapture.read(context) } }
        MoreReads(ecg.await(), healthspan.await(), lastDraw.await(), trials.await(), crash.await())
    }

    /**
     * What this phone has of the strap in use. Null when the list of devices or the readings could not be read: the page then says so, and
     * keeps what it had.
     */
    suspend fun loadStrap(context: Context, viewModel: AppViewModel, isSample: Boolean, nowSec: Long): StrapReads? = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            val devices = viewModel.pairedDevices()
            // The sample person's strap has no address, because nothing could connect to it.
            val straps = devices.filter { SourceIdentity.isWhoop(it) && (isSample || isPairedStrap(it)) }
            val device = straps.firstOrNull { it.status == DeviceStatus.active.name } ?: straps.firstOrNull()
            StrapReads(
                device = device,
                paired = devices.count(::isPairedStrap),
                charges = device?.let { ToolsAndMoreStore.readStrapCharges(viewModel.repoHandle, it.id, nowSec) }.orEmpty()
                    .mapNotNull { row -> row.soc?.let { StrapCharge(row.ts, it) } },
                newestHere = device?.let { ToolsAndMoreStore.readNewestHeartRate(viewModel.repoHandle, it.id) },
                ecg = if (isSample) null else runCatchingCancellable { viewModel.ble.claspEcg.readings() }.getOrNull()?.size,
                // What the strap said of itself at its last connection. It can be another strap's.
                lastLink = if (isSample) null else runCatchingCancellable { viewModel.ble.linkIdentitySnapshot() }.getOrNull()?.row
                    ?.takeIf { row -> device?.peripheralId?.let(LinkDeviceKey::of) == row.deviceKey },
                damaged = if (isSample) emptyList() else runCatchingCancellable { damagedStrapRecords(context) }.getOrDefault(emptyList()),
            )
        }.getOrNull()
    }

    private suspend fun <Value> ask(read: suspend () -> Value): TodayAnswer<Value> = withContext(Dispatchers.IO) {
        runCatchingCancellable { read() }.fold({ TodayAnswer.Known(it) }, { TodayAnswer.Failed })
    }

    suspend fun loadDataSourceCounts(viewModel: AppViewModel): DataSourceCountsSnapshot {
        val nowSec = System.currentTimeMillis() / 1000L
        val strapId = viewModel.activeStrapId
        val daysCount = withContext(Dispatchers.IO) { viewModel.mergedDays(strapId).size }
        return ToolsAndMoreStore.readDataSourceCounts(viewModel.repoHandle, strapId, daysCount, nowSec)
    }

    suspend fun loadDbStorageMetrics(context: Context, viewModel: AppViewModel): DbStorageMetrics =
        ToolsAndMoreStore.readDbStorageMetrics(context, viewModel.repoHandle)

    suspend fun exportChargeProvenanceCsv(context: Context, from: String, to: String): Pair<Int, String> =
        ToolsAndMoreStore.exportChargeProvenanceCsv(context, from, to)

    suspend fun exportStagedNightsCsv(context: Context, today: LocalDate, zone: ZoneId): Pair<Int, String> =
        ToolsAndMoreStore.exportStagedNightsCsv(context, today, zone)

    fun bloodworkInSample(context: Context): Boolean = com.noop.sample.inSample() ||
        (context.applicationContext as? com.noop.NoopApplication)?.isSampleProcess == true ||
        GooseSampleSandbox.isSampleActive(context) || GooseSessionClocks.current().capture().isSample

    suspend fun loadBloodworkSnapshot(
        context: Context,
        viewModel: AppViewModel,
        selectedDate: LocalDate,
    ): JournalResult<BiomarkerCoreBridge.UnifiedBiomarkerSnapshot> {
        val app = viewModel.noopApp
        if (context.applicationContext !== app) return JournalResult.Shut
        val admission = app.writerAdmission
        val generation = admission.currentGeneration()
        val strap = viewModel.activeStrapId
        val storedSample = app.isSampleProcess
        val sandbox = admission.isSampleMode
        fun current() = admission.isGenerationCurrent(generation) && viewModel.activeStrapId == strap &&
            app.isSampleProcess == storedSample && admission.isSampleMode == sandbox
        return withContext(Dispatchers.IO + GooseSessionClocks.element()) {
            if (!current()) return@withContext JournalResult.Shut
            val result = when {
                sandbox -> {
                    val panels = GooseSampleSandbox.fixtureFor(app, selectedDate).biohackStore.listBiomarkerPanels()
                    JournalResult.Done(BiomarkerCoreBridge.UnifiedBiomarkerSnapshot(
                        panels, panels.size, 0, panels.sumOf { it.readings.size },
                    ))
                }
                storedSample -> ToolsAndMoreStore.readSampleBloodwork(app)
                bloodworkInSample(app) -> JournalResult.Shut
                else -> ToolsAndMoreStore.loadUnifiedBloodworkSnapshot(app, viewModel.repoHandle, strap, selectedDate)
            }
            if (current()) result else JournalResult.Shut
        }
    }

    data class BloodworkFeedback(val status: ImportStatus, val detail: String) {
        val title: String get() = when (status) {
            ImportStatus.COMPLETE -> "Import complete"
            ImportStatus.PARTIAL -> "Partial import"
            ImportStatus.REFUSED -> "Import not saved"
            ImportStatus.UNCONFIRMED -> "Import unconfirmed"
        }
        val refresh: Boolean get() = status != ImportStatus.REFUSED
    }

    private fun refused(message: String) = BloodworkFeedback(ImportStatus.REFUSED, message)

    internal const val BLOODWORK_CONFLICT =
        "These results could replace another reading. Check duplicate markers, values and units. " +
            "For separate draws, include the time and UTC offset on each date."

    internal fun formatImportOutcome(result: JournalResult<BiomarkerCoreBridge.UnifiedImportOutcome>?): BloodworkFeedback {
        val outcome = when (result) {
            null -> return refused("Could not read this file. Choose a lab CSV.")
            JournalResult.Shut -> return refused("The journal is unavailable. No readings were saved.")
            JournalResult.Failed -> return BloodworkFeedback(ImportStatus.UNCONFIRMED, "Check your saved readings before importing again.")
            is JournalResult.Done -> result.value
        }
        val messages = mutableListOf<String>()
        val count = outcome.readingCount
        when {
            outcome.invalidInput -> messages += "No lab readings found. Check the date, marker and value columns."
            count > 0 -> messages += if (count == 1) "Saved 1 reading." else "Saved $count readings."
            outcome.status == ImportStatus.REFUSED -> messages += "No new readings were saved."
            outcome.unchangedReadings > 0 && outcome.mirror != MirrorStatus.NOT_ATTEMPTED ->
                messages += "These readings were already saved."
        }
        if (count > 0 && outcome.unchangedReadings > 0) {
            messages += "${outcome.unchangedReadings} unchanged."
        }
        when (outcome.mirror) {
            MirrorStatus.NOT_ATTEMPTED -> if (!outcome.invalidInput && outcome.status == ImportStatus.PARTIAL)
                messages += "Some readings were not saved. The Lab Book was not updated."
            MirrorStatus.FAILED -> messages += "The Lab Book update did not finish."
            MirrorStatus.CONFLICT -> messages += if (outcome.status == ImportStatus.REFUSED) {
                BLOODWORK_CONFLICT
            } else {
                "The vault kept the same-day readings. The Lab Book can show only one of them."
            }
            MirrorStatus.PROJECTION_FAILED -> messages += "The Lab Book has the readings, but its charts did not update fully."
            MirrorStatus.UNCONFIRMED -> messages += if (outcome.status == ImportStatus.REFUSED)
                "Could not check the existing Lab Book readings." else "Could not confirm the full Lab Book update."
            MirrorStatus.UPDATED -> if (count == 0) messages += "Updated the Lab Book."
            MirrorStatus.NOT_NEEDED, MirrorStatus.CURRENT -> Unit
        }
        if (outcome.rowsMirroredToCore > 0 && outcome.mirror in setOf(MirrorStatus.FAILED, MirrorStatus.UNCONFIRMED)) {
            val rows = outcome.rowsMirroredToCore
            messages += if (rows == 1) "Confirmed 1 Lab Book row." else "Confirmed $rows Lab Book rows."
        }
        if (outcome.status == ImportStatus.UNCONFIRMED) messages += "Check your saved readings before importing again."
        if (outcome.skippedRows > 0) messages += if (outcome.skippedRows == 1) "Skipped 1 row." else "Skipped ${outcome.skippedRows} rows."
        if (outcome.notMeasuredRows > 0) messages += "${outcome.notMeasuredRows} not measured."
        return BloodworkFeedback(outcome.status, messages.joinToString(" "))
    }

    fun bloodworkGeneration(context: Context): Long = ToolsAndMoreStore.bloodworkGeneration(context)

    private suspend fun importBloodwork(
        context: Context, generation: Long, perform: suspend () -> BloodworkFeedback,
    ): BloodworkFeedback = withContext(Dispatchers.IO + GooseSessionClocks.element()) {
        when {
            bloodworkInSample(context) -> refused("CSV import is disabled in Sample Mode.")
            !ToolsAndMoreStore.bloodworkAllowed(context, generation) -> refused("This session changed. Start the import again.")
            else -> perform()
        }
    }

    suspend fun importBloodworkCsvUri(
        context: Context, viewModel: AppViewModel, uri: Uri, generation: Long = bloodworkGeneration(context),
    ): BloodworkFeedback = importBloodwork(context, generation) {
        val (outcome, fileTooLarge) = ToolsAndMoreStore.importBloodworkCsvUri(context, viewModel.repoHandle, uri, generation)
        if (fileTooLarge) refused("CSV file exceeds the 32 MB size limit.") else formatImportOutcome(outcome)
    }

    suspend fun importBloodworkCsvText(
        context: Context, viewModel: AppViewModel, csv: String, generation: Long = bloodworkGeneration(context),
    ): BloodworkFeedback = importBloodwork(context, generation) {
        if (csv.length > BiomarkerCoreBridge.MAX_PASTE_CHARS) refused("Pasted CSV exceeds 512 KB. Choose the file instead.")
        else formatImportOutcome(ToolsAndMoreStore.importBloodworkCsvText(context, viewModel.repoHandle, csv, generation))
    }

    suspend fun loadBloodworkWearablePairings(
        context: Context,
        row: UnitSafeBiomarkerDisplay,
        panels: List<BiomarkerPanel>,
    ): List<BiomarkerWearableDrawPairing> = withContext(Dispatchers.IO + GooseSessionClocks.element()) {
        if (bloodworkInSample(context)) {
            return@withContext emptyList()
        }
        runCatchingCancellable {
            val readings = extractCanonicalMarkerReadings(row.delta.markerKey, row.delta.spec, panels)
                .filter { it.qualifier.isBlank() && it.value.isFinite() }
            val markerSeries = readings.map { it.date to it.value }
            if (markerSeries.isEmpty()) return@runCatchingCancellable emptyList()
            val dates = readings.mapNotNull { DayKey.parseOrNull(it.date) }
            val today = GooseSessionClocks.current().capture().civilDate
            val minDate = (dates.minOrNull() ?: today).minusDays(LabBookProjection.DEFAULT_WINDOW_DAYS.toLong() + 7L)
            val fromIso = DayKey.format(minDate)
            val toIso = DayKey.format(dates.maxOrNull() ?: today)
            val (rhr, hrv, sleep) = ToolsAndMoreStore.readBloodworkWearableSeries(context, fromIso, toIso)
            pairMarkerDrawsToWearableTrails(
                markerSeries = markerSeries,
                rhrSeries = rhr,
                hrvSeries = hrv,
                sleepMinutesSeries = sleep,
                windowDays = LabBookProjection.DEFAULT_WINDOW_DAYS,
            )
        }.getOrDefault(emptyList())
    }

    suspend fun loadExperimentsDay(
        context: Context,
        selectedDate: LocalDate,
        zone: ZoneId,
        metabolicMutex: Mutex,
    ): TrialDaySnapshot = withContext(Dispatchers.IO) {
        val dayKey = selectedDate.toString()
        val window = captureWindowSec(selectedDate, zone)
        if (GooseSampleSandbox.isSampleActive(context)) {
            val fixture = GooseSampleSandbox.fixtureFor(context, selectedDate, zone)
            val store = fixture.biohackStore
            val trials = store.listTrials()
            val active = trials.firstOrNull { it.state.isActiveTrial }
            val evidence = store.listEvidence()
            val rec = fixture.dayFor(selectedDate)
            // A trial sets a day's dose against the night after it, which is filed under the next day.
            val nextDay = selectedDate.plusDays(1).takeIf { it <= com.noop.domain.logicalDayNow(zone) }
            val metricVal = nextDay?.let { GooseSampleSandbox.fixtureFor(context, it, zone).dayFor(it) }?.let {
                extractMeasuredPrimaryMetric(
                    CoreReadDayView(
                        day = it.dayIso,
                        charge = it.charge,
                        deepMinutes = it.deepMinutes,
                        restingHr = it.restingHr,
                        hrv = it.hrv,
                    ),
                    active?.protocol?.primaryMetric,
                )
            }
            // DC-P3FBW-428: project sample day nutrition through the frozen FoodDayState projection, preserving missing data.
            val sampleFoodState: LoadState<FoodDayState> = rec?.foodDay?.let {
                LoadState.Loaded(coreFoodDayToState(it, dayKey, zone, generation = 0L, sourceRevision = 0L))
            } ?: LoadState.Unavailable(FailureReason.Unavailable)
            val log = metabolicMutex.withLock { store.metabolicLog(dayKey) }
            val projection = projectTrialsState(
                generation = 0L,
                sourceRevision = 0L,
                dayIso = dayKey,
                zoneId = zone.id,
                source = "sample",
                trials = trials,
                evidence = evidence,
                metabolicLog = log,
                nextNightValue = metricVal,
                foodDayState = sampleFoodState,
                notRead = false,
            )
            return@withContext TrialDaySnapshot(
                activeTrial = active,
                allTrials = trials,
                evidenceLedger = evidence,
                stack = store.listStack(),
                todayDoses = store.dosesForWindow(window.first, window.last),
                metabolicLog = log,
                todayPrimaryMetricValue = metricVal,
                foodDay = sampleFoodState,
                nextTrialNumber = BiohackTrialStoreOps.nextTrialNumber(store),
                customCompounds = store.listCustomCompounds(),
                compoundOverrides = store.listCompoundOverrides().associateBy { it.compoundId },
                trialsState = projection,
                notRead = false,
            )
        }
        val read = ToolsAndMoreStore.loadRealExperimentDayRaw(context, selectedDate, dayKey, window, metabolicMutex, zone)
        val raw = read.orNull() ?: run {
            val failed = read == JournalResult.Failed
            val unavailableFood = LoadState.Unavailable(if (failed) FailureReason.Storage else FailureReason.Unavailable)
            return@withContext TrialDaySnapshot(
                foodDay = unavailableFood,
                notRead = failed,
                trialsState = projectTrialsState(
                    generation = ToolsAndMoreStore.currentBiohackGeneration(),
                    sourceRevision = ToolsAndMoreStore.currentDataRevision(),
                    dayIso = dayKey,
                    zoneId = zone.id,
                    source = "live",
                    trials = emptyList(),
                    evidence = emptyList(),
                    metabolicLog = null,
                    nextNightValue = null,
                    foodDayState = unavailableFood,
                    notRead = failed,
                ),
            )
        }
        val journal = raw.journal
        val allTrials = ToolsAndMoreStore.readTrials(context).orNull() ?: listOfNotNull(journal.activeTrial)
        val metricVal = raw.nightAfter?.toCoreReadDayView()?.let {
            extractMeasuredPrimaryMetric(it, journal.activeTrial?.protocol?.primaryMetric)
        }
        val projection = projectTrialsState(
            generation = ToolsAndMoreStore.currentBiohackGeneration(),
            sourceRevision = raw.sourceRevision,
            dayIso = dayKey,
            zoneId = zone.id,
            source = "live",
            trials = allTrials,
            evidence = journal.evidence,
            metabolicLog = journal.metabolicLog,
            nextNightValue = metricVal,
            foodDayState = raw.foodDayState,
            notRead = false,
        )
        TrialDaySnapshot(
            activeTrial = journal.activeTrial,
            allTrials = allTrials,
            evidenceLedger = journal.evidence,
            stack = journal.stack,
            todayDoses = journal.doses,
            metabolicLog = journal.metabolicLog,
            todayPrimaryMetricValue = metricVal,
            foodDay = raw.foodDayState,
            nextTrialNumber = journal.nextTrialNumber,
            customCompounds = journal.customCompounds,
            compoundOverrides = journal.compoundOverrides.associateBy { it.compoundId },
            trialsState = projection,
            notRead = false,
        )
    }

    /** Null when the journal or the rest and sick days could not be read, which is not "no findings". */
    suspend fun loadPromotableJournalFindings(
        context: Context,
        selectedDate: LocalDate,
    ): List<JournalImpactRow>? = withContext(Dispatchers.IO) {
        if (GooseSampleSandbox.isSampleActive(context)) return@withContext emptyList()
        val (behaviorRows, outcomesAndCovariates, leftOut) =
            ToolsAndMoreStore.loadRealPromotableFindingsRaw(context, selectedDate) ?: return@withContext null
        runCatchingCancellable {
            val startDate = selectedDate.minusDays(364)
            val hrv = outcomesAndCovariates["HRV (ms)"].orEmpty()
            val sleep = outcomesAndCovariates["SleepMinutes"].orEmpty()
            val rhr = outcomesAndCovariates["Resting HR"].orEmpty()
            val outcomes = mapOf(
                "Recovery %" to outcomesAndCovariates["Recovery %"].orEmpty(),
                "HRV (ms)" to hrv.filterKeys { it >= startDate },
                "Resting HR" to rhr.filterKeys { it >= startDate },
            )
            val evaluated = JournalImpactEngine.evaluate(
                outcomesByName = outcomes,
                journalRows = behaviorRows,
                feverDays = leftOut.mapTo(HashSet(), LocalDate::parse),
                followingNightOnly = true,
                covariates = mapOf(
                    JournalCovariate.Hrv to hrv,
                    JournalCovariate.SleepMinutes to sleep,
                    JournalCovariate.RestingHr to rhr,
                ),
            )
            extractPromotableJournalFindings(evaluated, limit = 3)
        }.getOrNull()
    }

    fun readMetabolicLog(
        context: Context,
        selectedDate: LocalDate,
        dayKey: String,
        zone: ZoneId,
    ): MetabolicDayLog =
        if (GooseSampleSandbox.isSampleActive(context)) {
            GooseSampleSandbox.fixtureFor(context, selectedDate, zone).biohackStore.metabolicLog(dayKey)
                ?: MetabolicDayLog(date = dayKey)
        } else {
            ToolsAndMoreStore.readMetabolicLog(context, dayKey) ?: MetabolicDayLog(date = dayKey)
        }

    fun saveMetabolicLog(context: Context, next: MetabolicDayLog) {
        if (!GooseSampleSandbox.isSampleActive(context)) {
            ToolsAndMoreStore.saveMetabolicLog(context, next)
        }
    }

    suspend fun updateMetabolicLogSerialized(
        context: Context,
        selectedDate: LocalDate,
        dayKey: String,
        zone: ZoneId,
        mutex: Mutex,
        transform: (MetabolicDayLog) -> MetabolicDayLog,
    ): MetabolicDayLog? {
        if (GooseSampleSandbox.isSampleActive(context)) return null
        return withContext(Dispatchers.IO) {
            applySerializedMetabolicMutation(
                mutex = mutex,
                readLatest = { readMetabolicLog(context, selectedDate, dayKey, zone) },
                writeUpdated = { saveMetabolicLog(context, it) },
                transform = transform,
            )
        }
    }

    fun promoteJournalFindingToTrial(
        context: Context,
        finding: JournalImpactRow,
        nowSec: Long,
        expectedActiveTrialId: String? = null,
        verifyExpectedActive: Boolean = false,
    ): TrialRecord? {
        if (GooseSampleSandbox.isSampleActive(context)) return null
        if (finding.lagDays != 1) return null
        if (Nof1ProtocolEngine.primaryMetricForJournalOutcome(finding.outcome) == null) return null
        if (minOf(finding.nYes, finding.nNo) < JournalImpactEngine.MIN_GROUP_SIZE || finding.effectDelta == null) return null
        return ToolsAndMoreStore.activateNewTrial(
            context = context,
            nowSec = nowSec,
            expectedActiveTrialId = expectedActiveTrialId,
            verifyExpectedActive = verifyExpectedActive,
        ) { trialId, hypothesisId ->
            Nof1ProtocolEngine.promoteFromJournalImpact(
                finding = finding,
                trialId = trialId,
                hypothesisId = hypothesisId,
                frozenAtEpochSec = nowSec,
            )
        }
    }

    fun recordTrialObservation(
        context: Context,
        trial: TrialRecord,
        dayKey: String,
        metricVal: Double,
        taken: Boolean,
        confounders: Set<ConfounderType>,
    ): TrialRecord? {
        if (GooseSampleSandbox.isSampleActive(context)) return null
        val updated = Nof1ProtocolEngine.recordObservation(
            trial,
            DailyTrialObservation(dayKey, metricVal, doseTaken = taken, confounders = confounders),
        )
        ToolsAndMoreStore.saveTrial(context, updated)
        return updated
    }

    private fun restAndSickDays(context: Context, trial: TrialRecord): Set<String>? {
        val days = (trial.baselineObservations + trial.activeObservations + trial.washoutObservations).map { it.date }
        val first = days.minOrNull() ?: return emptySet()
        // The night of the last day is filed on the day after it.
        return ToolsAndMoreStore.daysLeftOutBlocking(context, first, LocalDate.parse(days.max()).plusDays(1).toString())
    }

    /** Throws [DaysNotLoaded] when the verdict is asked for and the rest and sick days cannot be read. */
    fun advanceTrial(context: Context, trial: TrialRecord, nowSec: Long): TrialRecord? {
        if (GooseSampleSandbox.isSampleActive(context)) return null
        val evidenceId = if (trial.state == ProtocolState.VERDICT_AUDIT) "E-${ToolsAndMoreStore.nextTrialNumber(context)}" else ""
        val next = try {
            when (trial.state) {
                ProtocolState.HYPOTHESIS -> Nof1ProtocolEngine.beginBaselineGate(trial, nowSec)
                ProtocolState.BASELINE_GATE -> Nof1ProtocolEngine.startActiveStack(trial, nowSec)
                ProtocolState.ACTIVE_STACK -> Nof1ProtocolEngine.beginWashout(trial, nowSec)
                ProtocolState.WASHOUT -> Nof1ProtocolEngine.enterVerdictAudit(trial, nowSec)
                ProtocolState.VERDICT_AUDIT -> Nof1ProtocolEngine.finalizeVerdict(
                    trial = trial,
                    leftOut = restAndSickDays(context, trial),
                    evidenceId = evidenceId,
                    nowSec = nowSec,
                )
                else -> trial
            }
        } catch (e: DaysNotLoaded) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (next != null) ToolsAndMoreStore.saveTrial(context, next)
        return next
    }

    fun freezeNewProtocolTrial(
        context: Context,
        compound: String,
        doseMg: Double,
        timing: String,
        metric: PrimaryMetric,
        direction: EffectDirection,
        washoutDays: Int,
        activeDaysRequired: Int,
        nowSec: Long,
        expectedActiveTrialId: String? = null,
        verifyExpectedActive: Boolean = false,
    ): TrialActivationResult? {
        if (GooseSampleSandbox.isSampleActive(context)) return null
        return ToolsAndMoreStore.activateNewTrialResult(
            context = context,
            nowSec = nowSec,
            expectedActiveTrialId = expectedActiveTrialId,
            verifyExpectedActive = verifyExpectedActive,
        ) { trialId, hypothesisId ->
            val created = Nof1ProtocolEngine.createFrozenTrial(
                trialId = trialId,
                hypothesisId = hypothesisId,
                hypothesisStatement = "$compound (${formatTrialDoseMgLabel(doseMg)}, $timing) shifts ${metric.displayName}",
                competingHypothesis = "H0: Natural longitudinal drift or confounders explain shift",
                compound = compound,
                doseMg = doseMg,
                timingRule = timing,
                primaryMetric = metric,
                expectedDirection = direction,
                activeDaysRequired = activeDaysRequired,
                washoutDays = washoutDays,
                frozenAtEpochSec = nowSec,
            )
            Nof1ProtocolEngine.beginBaselineGate(created, nowSec)
        }
    }

    internal fun projectTrialsState(
        generation: Long,
        sourceRevision: Long,
        dayIso: String,
        zoneId: String,
        source: String?,
        trials: List<TrialRecord>,
        evidence: List<EvidenceEntry>,
        metabolicLog: MetabolicDayLog?,
        nextNightValue: Double?,
        foodDayState: LoadState<FoodDayState>,
        notRead: Boolean,
    ): TrialsState {
        val missing = ArrayList<String>()
        if (notRead) missing.add("not_read")
        if (nextNightValue == null) missing.add("night_unmeasured")
        if (foodDayState is LoadState.Unavailable) missing.add("food_unread")

        val trialIds = ArrayList<String>(trials.size + evidence.size)
        val phases = ArrayList<String>(trials.size + evidence.size)
        val protocolIds = ArrayList<String>(trials.size + evidence.size)
        val seenIds = HashSet<String>()

        for (trial in trials) {
            if (seenIds.add(trial.protocol.trialId)) {
                trialIds.add(trial.protocol.trialId)
                phases.add(trial.state.name)
                protocolIds.add(formatActiveProtocolHeadline(trial.protocol))
            }
        }
        for (entry in evidence) {
            if (seenIds.add(entry.trialId)) {
                trialIds.add(entry.trialId)
                phases.add(entry.verdict.name)
                protocolIds.add(entry.compound)
            }
        }

        val active = trials.firstOrNull { it.state.isActiveTrial }
        val activeObs = active?.let { it.baselineObservations + it.activeObservations + it.washoutObservations }.orEmpty()
        val latestEvidence = evidence.lastOrNull()
        val observations = buildList {
            for (obs in activeObs) add(obs.metricValue)
            if (nextNightValue != null && activeObs.none { it.date == dayIso }) add(nextNightValue)
        }
        val dayKeys = buildList {
            for (obs in activeObs) add(obs.date)
            if (nextNightValue != null && activeObs.none { it.date == dayIso }) add(dayIso)
        }

        return TrialsState(
            generation = generation,
            sourceRevision = sourceRevision,
            dayISO = dayIso,
            zoneID = zoneId,
            source = source,
            missingReasons = missing,
            trialIds = trialIds,
            eligibleDays = active?.activeObservations?.size ?: 0,
            delta = (active?.evidence ?: latestEvidence)?.effect?.pointEstimate,
            phases = phases,
            protocolIds = protocolIds,
            dayKeys = dayKeys,
            confounders = metabolicLog?.confounders?.map { it.name }?.sorted().orEmpty(),
            observations = observations,
            lower = (active?.evidence ?: latestEvidence)?.effect?.ciLower95,
            upper = (active?.evidence ?: latestEvidence)?.effect?.ciUpper95,
        )
    }
}

internal data class TrialDaySnapshot(
    val activeTrial: TrialRecord? = null,
    val allTrials: List<TrialRecord> = emptyList(),
    val evidenceLedger: List<EvidenceEntry> = emptyList(),
    val stack: List<StackCompound> = emptyList(),
    val todayDoses: List<DoseEvent> = emptyList(),
    val metabolicLog: MetabolicDayLog? = null,
    val todayPrimaryMetricValue: Double? = null,
    val foodDay: LoadState<FoodDayState> = LoadState.Unavailable(FailureReason.Unavailable),
    val nextTrialNumber: Int = 101,
    val customCompounds: List<PkCompoundSpec> = emptyList(),
    val compoundOverrides: Map<String, PkCompoundOverride> = emptyMap(),
    val trialsState: TrialsState = TrialsState(
        generation = 0L,
        sourceRevision = 0L,
        dayISO = "",
        zoneID = "UTC",
        source = null,
        missingReasons = listOf("loading"),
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
    val notRead: Boolean = false,
)
