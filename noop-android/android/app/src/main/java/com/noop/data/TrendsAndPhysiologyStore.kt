package com.noop.data

import android.content.Context
import com.noop.NoopApplication
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.SleepNapCandidate
import com.noop.analytics.SleepProvenance
import com.noop.analytics.SleepRegularity
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkStepMarker
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.CoreHeartZones
import com.noop.core.CoreBiohack
import com.noop.core.CoreAgeLess
import com.noop.core.CoreChargeDrivers
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreChargeRange
import com.noop.core.DeviceId
import com.noop.core.MotionNightEpochsRequest
import com.noop.core.StorePort
import com.noop.core.requireStore
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreFeatures
import com.noop.core.CoreFood
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseSpacetime
import com.noop.core.CoreGooseWire
import com.noop.core.CoreStoreError
import com.noop.core.Result as CoreResult
import com.noop.core.CoreJournal
import com.noop.core.CoreMetricDetail
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreRecord
import com.noop.core.CoreSleepDebt
import com.noop.core.CoreSleepEpochs
import com.noop.core.CoreSleepProvenance
import com.noop.core.CoreSleepSessions
import com.noop.core.CoreStoredInputs
import com.noop.core.CoreStress
import com.noop.core.CoreWorkoutEffort
import com.noop.core.CoreWrite
import com.noop.core.NightRef
import com.noop.core.toJson
import com.noop.core.runCatchingCancellable
import com.noop.domain.LogicalDay
import com.noop.mgcore.BunkModeMotionProxy
import com.noop.mgcore.MotionNight
import com.noop.mgcore.SleepEpoch
import com.noop.mgcore.WristGravity
import com.noop.prefs.ProfileStore
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.NavigableMap
import java.util.TreeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

typealias CoreReadDay = CoreRead.Day
typealias CoreReadNight = CoreRead.Night
typealias CoreReadNightStage = CoreRead.Night.Stage
typealias CoreReadHeartPoint = CoreRead.HeartPoint
typealias CoreReadNap = CoreRead.Nap
typealias CoreReadPoint = CoreRead.Point
typealias CoreReadMetric = CoreRead.Metric
typealias CoreReadWakeTarget = CoreRead.WakeTarget
typealias CoreReadSleepBlock = CoreRead.SleepBlock
typealias CoreFoodDayModel = CoreFood.Day
typealias CoreFoodMealModel = CoreFood.Meal
typealias CoreStressDayModel = CoreStress.Day
typealias CoreSleepDebtLedger = CoreSleepDebt.Ledger
typealias CoreChargeDriversOutput = CoreChargeDrivers.Output
typealias CoreChargeRangeRange = CoreChargeRange.Range
typealias CoreWorkoutDayEffort = CoreWorkoutEffort.DayEffort
typealias CoreWorkoutEffortResult = CoreWorkoutEffort.WorkoutEffort
typealias CoreEnergyDailyBurn = CoreEnergyDetail.DailyBurn
typealias CoreJournalEntry = CoreJournal.Entry
typealias CoreMetricInsights = CoreMetricDetail.Insights
typealias CoreMetricCorrelation = CoreMetricDetail.Correlation
typealias CoreSleepEpochsNight = CoreSleepEpochs.Night
typealias CoreSleepProvenanceRecord = SleepProvenance
typealias CoreSleepRegularityRecord = SleepRegularity
typealias CoreSleepNapCandidate = SleepNapCandidate
typealias CoreChargeProvenanceRecord = ChargeProvenance

/**
 * Off-main data & Core gateway for M4 (`Trends`, `MetricHistory`, `Recovery`, `Health`, `Stress`, `Breathe`,
 * `Sleep`, `Strain`, `WorkoutDetail`, `PreviousHistory`).
 *
 * Lives in `com.noop.data` (outside `com.noop.ui`) with zero UI imports so `GooseDesignSystemBoundaryTest` and
 * `source_guard.py` (`non_ui_to_ui_imports = 0/0`) stay green while M4 screens never touch SQLite/Core/Repo directly.
 */
object TrendsAndPhysiologyStore {

    fun isSampleMode(context: Context): Boolean =
        NoopApplication.writerAdmissionOrNull(context)?.isSampleMode == true

    val dataRevision: StateFlow<Long>
        get() = CoreReaderState.dataRevision

    val isCoreAvailable: Boolean
        get() = CoreReaderState.coreAvailable

    fun activeDeviceId(): String = CoreReaderState.readerScope.activeDeviceId

    internal fun <T> withReaderScope(block: (com.noop.core.CoreReaderSnapshot) -> T): T =
        CoreReaderState.withReaderScope(block)

    fun noteDataChanged() = CoreReaderState.noteDataChanged()

    suspend fun openCoreRead(context: Context) = withContext(Dispatchers.IO) {
        if (!isSampleMode(context)) CoreRead.open(context)
    }

    fun openCoreReadBlocking(context: Context) {
        if (!isSampleMode(context)) CoreRead.open(context)
    }

    // ---- Goose Core / Spacetime Bridges ----

    data class TrendsBundleExtras(
        val doses: List<CoreGooseWire.DoseRecord> = emptyList(),
        val mealEpochsSec: List<Long> = emptyList(),
        val customCompounds: List<PkCompoundSpec> = emptyList(),
        val compoundOverrides: List<CoreGooseWire.CompoundOverride> = emptyList(),
        val biomarkerDeltas: List<BiomarkerIntervalDto> = emptyList(),
        val programPhaseBandsByCompound: Map<String, List<ProgramPhaseBandDto>> = emptyMap(),
    )

    suspend fun loadTrendsSnapshot(
        context: Context,
        inputs: CoreGooseWire.TrendsInputs,
    ): TrendsDto? = withContext(Dispatchers.IO) {
        if (!CoreGoose.available) return@withContext null
        runCatchingCancellable { CoreGoose.trends(inputs) }.getOrNull()
    }

    suspend fun loadTrendsBundleInputs(
        context: Context,
        anchor: LocalDate,
        zone: ZoneId,
        nowEpochSec: Long,
    ): TrendsBundleExtras = withContext(Dispatchers.IO) {
        val sample = isSampleMode(context)
        val appContext = context.applicationContext ?: context
        val biohackStore = if (sample) {
            GooseStoreGateway.sampleBioStoreProvider?.invoke(appContext, anchor)
                ?: return@withContext TrendsBundleExtras()
        } else {
            BiohackStoreProvider.openOrNull(appContext, "trends") ?: return@withContext TrendsBundleExtras()
        }
        val lookbackStartSec = anchor.minusDays(180).atStartOfDay(zone).toEpochSecond()
        val endSec = LogicalDay.window(anchor, zone).last
        val doses = runCatchingCancellable {
            biohackStore.dosesForWindow(lookbackStartSec, endSec)
                .map { CoreGooseWire.DoseRecord.of(it.toPkDoseInput(), it.externalRefId) }
        }.getOrDefault(emptyList())
        val customCompounds = runCatchingCancellable { biohackStore.listCustomCompounds() }.getOrDefault(emptyList())
        val overrides = runCatchingCancellable {
            biohackStore.listCompoundOverrides()
                .map { CoreGooseWire.CompoundOverride(it.compoundId, it.overrideHalfLifeHours, it.note) }
        }.getOrDefault(emptyList())
        val schedules = runCatchingCancellable { biohackStore.activeSchedules() }.getOrDefault(emptyList())
        val mealEpochsSec = runCatchingCancellable {
            biohackStore.listMetabolicLogs().mapNotNull { it.lastMealEpochSec }.distinct().sorted()
        }.getOrDefault(emptyList())

        val doorBundle = if (!sample && CoreBiohack.available) {
            runCatchingCancellable {
                val todayIso = LogicalDay.of(Instant.ofEpochSecond(nowEpochSec), zone).toString()
                CoreBiohack.doorBundle(
                    CoreBiohack.DoorBundleArgs(
                        dbPath = CoreBiohack.defaultDbPath(appContext),
                        zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowEpochSec)),
                        nowEpochSec = nowEpochSec,
                        todayIso = todayIso,
                    ),
                )
            }.getOrNull()
        } else {
            null
        }
        val biomarkerDeltas = doorBundle?.programRollups
            ?.flatMap { it.biomarkerDeltas }
            ?.distinctBy { "${it.markerKey}:${it.latestDate}:${it.previousDate}" }
            .orEmpty()
        val windowStart = anchor.minusDays(89)
        val bands = if (sample || !CoreBiohack.available) emptyMap() else {
            programPhaseBands(CoreBiohack.defaultDbPath(appContext), doorBundle?.programs.orEmpty(), schedules, windowStart, anchor, nowEpochSec, zone, customCompounds)
        }
        TrendsBundleExtras(
            doses = doses,
            mealEpochsSec = mealEpochsSec,
            customCompounds = customCompounds,
            compoundOverrides = overrides,
            biomarkerDeltas = biomarkerDeltas,
            programPhaseBandsByCompound = bands,
        )
    }

    /** The phases of each compound's schedule over the window, from the core's calendar. A schedule it cannot answer for has none. */
    internal suspend fun programPhaseBands(
        dbPath: String,
        programs: List<ProgramSummaryDto>,
        schedules: List<DoseSchedule>,
        windowStart: LocalDate,
        windowEnd: LocalDate,
        nowEpochSec: Long,
        zone: ZoneId,
        customCompounds: List<PkCompoundSpec> = emptyList(),
    ): Map<String, List<ProgramPhaseBandDto>> {
        if (schedules.isEmpty()) return emptyMap()
        val programsById = programs.associateBy { it.id }
        val states = runCatchingCancellable {
            CoreBiohack.dueGroups(
                CoreBiohack.DueGroupsArgs(dbPath, CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowEpochSec)), nowEpochSec),
            ).scheduleStates.associateBy { it.scheduleId }
        }.getOrDefault(emptyMap())
        val out = linkedMapOf<String, List<ProgramPhaseBandDto>>()
        for (schedule in schedules.filter { it.active }) {
            val compoundId = (
                ClinicalCatalog.findByIdOrAlias(customCompounds, schedule.compoundId)
                    ?: ClinicalCatalog.findByIdOrAlias(schedule.compoundId)
                )?.id ?: schedule.compoundId
            if (compoundId in out) continue
            val programEnd = schedule.programId?.let { programsById[it]?.endDayIso }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val days = runCatchingCancellable {
                SchedulePhaseReads.load(dbPath, schedule, windowStart, windowEnd, nowEpochSec, zone, states[schedule.id])
            }.getOrDefault(emptyList()).filter { programEnd == null || it.day <= programEnd }
            val bands = SchedulePhaseReads.bands(days, windowStart)
            if (bands.isNotEmpty()) out[compoundId] = bands
        }
        return out
    }

    suspend fun alignPhaseLock(
        context: Context,
        args: CoreGooseSpacetime.PhaseLockArgs,
    ): CoreGooseSpacetime.PhaseLockWire? = withContext(Dispatchers.IO) {
        if (!CoreGooseSpacetime.available) return@withContext null
        runCatchingCancellable { CoreGooseSpacetime.phaseLock(args) }.getOrNull()
    }

    // ---- Logical Day (04:00 rollover) Dose Grouping ----

    fun groupDosesByLogicalDay(doses: List<DoseEvent>, zone: ZoneId): NavigableMap<LocalDate, List<DoseEvent>> {
        val grouped = TreeMap<LocalDate, MutableList<DoseEvent>>()
        for (dose in doses.sortedWith(compareBy<DoseEvent> { it.takenAtEpochSec }.thenBy { it.id })) {
            val day = LogicalDay.of(Instant.ofEpochSecond(dose.takenAtEpochSec), zone)
            grouped.getOrPut(day) { ArrayList() }.add(dose)
        }
        val out = TreeMap<LocalDate, List<DoseEvent>>()
        for ((day, list) in grouped) out[day] = list
        return out
    }

    // ---- CoreRead / CoreProvenance / CoreSleepDebt / CoreStress / CoreFood ----

    suspend fun readSeries(
        metric: CoreReadMetric,
        fromIso: String,
        toIso: String,
    ): List<CoreReadPoint> = withContext(Dispatchers.IO) {
        runCatchingCancellable { CoreRead.series(metric, fromIso, toIso) }.getOrDefault(emptyList())
    }

    /** Retain the checked read for a page. Only a successful empty reply means no readings. */
    internal suspend fun measurementSeries(
        metric: CoreReadMetric, fromIso: String, toIso: String,
    ): List<CoreReadPoint> = withContext(Dispatchers.IO) {
        if (metric == CoreReadMetric.Spo2) {
            return@withContext com.noop.corebridge.MetricHistoryAdapter.oxygen(
                LocalDate.parse(fromIso), LocalDate.parse(toIso),
            ).map { CoreReadPoint(it.day.toString(), it.value, isOpen = it.open,
                source = it.source, isBeingWorkedOut = it.beingWorkedOut) }
        }
        when (val result = CoreRead.seriesResult(metric, fromIso, toIso)) {
            is com.noop.core.ReadResult.Ready -> result.value
            com.noop.core.ReadResult.Missing -> emptyList()
            is com.noop.core.ReadResult.Failed -> error("Measurement series unavailable")
        }.mapNotNull { point ->
            if (metric == CoreReadMetric.Effort) {
                com.noop.domain.GooseLogic.effortToWhoopStrain(point.value)?.let { point.copy(value = it) }
            } else point.takeIf { it.value.isFinite() }
        }
    }

    suspend fun readDay(context: Context, dayIso: String): CoreReadDay? = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext null
        runCatchingCancellable {
            CoreRead.open(context)
            CoreRead.day(dayIso)
        }.getOrNull()
    }

    suspend fun readNights(
        context: Context,
        fromSec: Long,
        toSec: Long,
    ): List<CoreReadNight> = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext emptyList()
        runCatchingCancellable {
            CoreRead.open(context)
            CoreRead.nights(fromSec, toSec)
        }.getOrDefault(emptyList())
    }

    suspend fun readNightsDirect(fromSec: Long, toSec: Long): List<CoreReadNight> = withContext(Dispatchers.IO) {
        runCatchingCancellable { CoreRead.nights(fromSec, toSec) }.getOrDefault(emptyList())
    }

    /** The core's night of [date] and of the day before; null in sample mode and when it could not be read. */
    suspend fun readNightOfDay(context: Context, date: LocalDate): CoreRead.NightOfDay? = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext null
        runCatchingCancellable {
            CoreRead.open(context)
            CoreRead.nightOfDay(date.toString())
        }.getOrNull()
    }

    /** The core's count of the nights up to [date]'s; null when it could not say. */
    suspend fun readNightsRecorded(date: LocalDate): Int? = withContext(Dispatchers.IO) {
        runCatchingCancellable { CoreRead.nightsRecorded(date.toString()) }.getOrNull()
    }

    suspend fun readNaps(
        context: Context,
        fromSec: Long,
        toSec: Long,
    ): List<CoreReadNap> = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext emptyList()
        runCatchingCancellable {
            CoreRead.open(context)
            CoreRead.naps(fromSec, toSec)
        }.getOrDefault(emptyList())
    }

    suspend fun readHeartRate(
        context: Context,
        fromSec: Long,
        toSec: Long,
    ): List<CoreReadHeartPoint> = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext emptyList()
        runCatchingCancellable {
            CoreRead.open(context)
            CoreRead.heartRate(fromSec, toSec)
        }.getOrDefault(emptyList())
    }

    /** Tonight's sleep need from the core; null when it could not be read. */
    suspend fun readTonightNeed(): com.noop.core.TonightNeed? = withContext(Dispatchers.IO) { com.noop.core.CoreTonightNeed.read() }

    suspend fun readSleepDebtLedger(fromDate: LocalDate? = null): CoreSleepDebtLedger? = withContext(Dispatchers.IO) {
        runCatchingCancellable { CoreSleepDebt.read(from = fromDate) }.getOrNull()
    }

    /** The debt as of the end of [day], worded by the core; null when it could not be read. */
    suspend fun readSleepDebt(day: LocalDate): CoreSleepDebt.Answer? = withContext(Dispatchers.IO) {
        runCatchingCancellable { CoreSleepDebt.answer(day = day) }.getOrNull()
    }

    /** The core's zones of [day]; null when it has none or could not be read. */
    suspend fun readHeartZones(context: Context, day: LocalDate): CoreHeartZones.Zones? = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            CoreRead.open(context)
            CoreHeartZones.forDay(day.toString())
        }.getOrNull()
    }

    /** The core's zones of a workout that began at [startSec]; null when it has none or could not be read. */
    suspend fun readWorkoutZones(context: Context, startSec: Long): CoreHeartZones.Zones? = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            CoreRead.open(context)
            CoreHeartZones.forWorkout(startSec)
        }.getOrNull()
    }

    /** The core's energy of a stored workout; null when nothing can price it or it could not be read. */
    suspend fun readWorkoutEnergy(context: Context, row: WorkoutRow): CoreRead.WorkoutEnergy? = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            CoreRead.open(context)
            CoreRead.workoutEnergy(row)
        }.getOrNull()
    }

    /** The core's energy of the running workout by now, from the recording it keeps. */
    suspend fun readRunningWorkoutEnergy(context: Context): CoreRead.WorkoutEnergy? = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            CoreRead.open(context)
            CoreRead.runningWorkoutEnergy()
        }.getOrNull()
    }

    /** The core's rest and sick days of a span; null when it could not say. */
    suspend fun readDaysLeftOut(from: LocalDate, to: LocalDate): Set<String>? = withContext(Dispatchers.IO) {
        runCatchingCancellable { CoreRead.daysLeftOut(from.toString(), to.toString()) }.getOrNull()
    }

    suspend fun readSleepRegularity(dayIso: String, windowDays: Int = 7): CoreSleepRegularityRecord? =
        withContext(Dispatchers.IO) {
            runCatchingCancellable { CoreSleepProvenance.regularityForDay(dayIso, windowDays = windowDays) }.getOrNull()
        }

    suspend fun readSleepProvenance(ref: NightRef): CoreSleepProvenanceRecord? = withContext(Dispatchers.IO) {
        runCatchingCancellable { CoreRead.sleepProvenance(ref) }.getOrNull()
    }

    suspend fun readSleepEpochs(ref: NightRef, includeFeatures: Boolean = true): CoreSleepEpochs.Response? =
        withContext(Dispatchers.IO) {
            runCatchingCancellable { CoreRead.sleepEpochs(ref, includeFeatures) }.getOrNull()
        }

    suspend fun readSleepNapCandidates(dayIso: String, dismissedIds: List<String>): List<CoreSleepNapCandidate> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable { CoreSleepProvenance.napCandidatesForDay(dayIso, dismissedIds) }.getOrNull().orEmpty()
        }

    suspend fun readSleepSessionsUnion(
        computed: Boolean,
        fromSec: Long,
        toSec: Long,
        limit: Int = 4000,
        deviceId: String = "",
    ): List<SleepSession>? = withContext(Dispatchers.IO) {
        runCatchingCancellable { CoreSleepSessions.union(computed, fromSec, toSec, limit, deviceId) }.getOrNull()
    }

    internal suspend fun editSleep(
        ref: NightRef,
        startSec: Long,
        endSec: Long,
        method: String,
        motionAwareWake: Boolean,
        writer: CoreWrite = CoreWrite(),
    ): Int = withContext(Dispatchers.IO) {
        writer.editSleep(ref, startSec, endSec, method, motionAwareWake)
    }

    internal suspend fun deleteSleep(
        ref: NightRef,
        writer: CoreWrite = CoreWrite(),
    ): List<SleepSession> = withContext(Dispatchers.IO) {
        runCatchingCancellable { writer.deleteSleep(ref) }.getOrDefault(emptyList())
    }

    suspend fun readStressDay(dayIso: String, personalBaseline: Boolean): CoreStressDayModel? =
        withContext(Dispatchers.IO) {
            runCatchingCancellable { CoreStress.day(day = dayIso, personalBaseline = personalBaseline) }.getOrNull()
        }

    suspend fun readChargeDrivers(dayIso: String): CoreChargeDriversOutput? = withContext(Dispatchers.IO) {
        runCatchingCancellable { CoreChargeDrivers.forDay(dayIso) }.getOrNull()
    }

    suspend fun readChargeProvenance(dayIso: String): CoreChargeProvenanceRecord? = withContext(Dispatchers.IO) {
        runCatchingCancellable { CoreChargeProvenance.forDay(dayIso) }.getOrNull()
    }

    suspend fun readChargeProvenanceRange(fromIso: String, toIso: String): List<CoreChargeProvenanceRecord> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable { CoreChargeProvenance.forRange(fromIso, toIso) }.getOrNull().orEmpty()
        }

    fun computeChargeRange(value: Double, beforeValues: List<Double>): CoreChargeRangeRange? =
        CoreChargeRange.of(value, beforeValues)

    suspend fun readEnergyBurns(
        context: Context,
        fromIso: String,
        toIso: String,
        dismissedWorkouts: List<String>,
    ): List<CoreEnergyDailyBurn> = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext emptyList()
        runCatchingCancellable { CoreEnergyDetail.burns(context, fromIso, toIso, dismissedWorkouts) }.getOrDefault(emptyList())
    }

    suspend fun readDayEffort(
        context: Context,
        dayIso: String,
        restingHr: Int?,
        dismissedWorkouts: List<String>,
        curve: Boolean = false,
    ): CoreWorkoutDayEffort? = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext null
        runCatchingCancellable {
            CoreWorkoutEffort.readDay(context, dayIso, restingHr, dismissedWorkouts, curve = curve)
        }.getOrNull()
    }

    suspend fun readWorkoutEffort(
        context: Context,
        start: Long,
        end: Long,
        source: String,
        deviceId: String,
        sport: String,
        restingHr: Int?,
        isAuthoritativeCessation: Boolean,
        resumedAtTs: Long?,
        hasContinuousContact: Boolean,
    ): CoreWorkoutEffortResult? = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext null
        runCatchingCancellable {
            CoreWorkoutEffort.readWorkout(
                context = context,
                start = start,
                end = end,
                source = source,
                deviceId = deviceId,
                sport = sport,
                restingHr = restingHr,
                isAuthoritativeCessation = isAuthoritativeCessation,
                resumedAtTs = resumedAtTs,
                hasContinuousContact = hasContinuousContact,
            )
        }.getOrNull()
    }

    suspend fun readFoodDayUncached(context: Context, dayIso: String): CoreFoodDayModel? = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext null
        runCatchingCancellable { CoreFood.dayUncached(dayIso) }.getOrNull()
    }

    internal suspend fun readFoodDaysInRange(
        context: Context,
        firstDay: LocalDate,
        lastDay: LocalDate,
    ): List<FoodMealDay>? = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext null
        runCatchingCancellable { CoreFood.daysInRange(firstDay, lastDay) }.getOrNull()
    }

    suspend fun readMergedJournalEntries(
        repo: WhoopRepository,
        activeStrapId: String,
        fromIso: String,
        toIso: String,
    ): List<JournalEntry> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            com.noop.domain.readMergedJournal(repo, activeStrapId, fromIso, toIso)
        }.getOrDefault(emptyList())
    }

    suspend fun writeNativeJournalAnswer(
        repo: WhoopRepository,
        dayKey: String,
        question: String,
        answeredYes: Boolean,
    ) = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            com.noop.domain.writeNativeJournalAnswer(repo, dayKey, question, answeredYes)
        }
    }

    /** Takes back the answer this phone stored. An imported answer to the same question is left as it is. */
    suspend fun clearNativeJournalAnswer(repo: WhoopRepository, dayKey: String, question: String) = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            com.noop.domain.JournalIsolation.clearNativeOverride(dayKey, question) { device, day, q -> repo.deleteJournalEntry(device, day, q) }
        }
    }

    suspend fun readJournalDays(
        context: Context,
        fromIso: String,
        toIso: String,
    ): List<CoreJournalEntry> = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext emptyList()
        runCatchingCancellable { CoreJournal.day(fromIso, toIso) }.getOrNull().orEmpty()
    }

    suspend fun readMetricInsights(
        catalogKey: String,
        catalogSource: String,
        series: List<Pair<String, Double>>,
        windowed: List<Pair<String, Double>>,
        isAll: Boolean,
        revision: Int,
        windowDays: Int? = null,
    ): CoreMetricInsights? = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            CoreMetricDetail.insights(
                catalogKey = catalogKey,
                catalogSource = catalogSource,
                series = series,
                windowed = windowed,
                isAll = isAll,
                revision = revision,
                windowDays = windowDays,
            )
        }.getOrNull()
    }

    suspend fun readStoredMetricSeries(
        repo: WhoopRepository,
        strapId: String,
        key: String,
        fromIso: String,
        toIso: String,
    ): List<MetricSeriesRow> = withContext(Dispatchers.IO) {
        val repoRows = runCatchingCancellable {
            repo.metricSeriesComputedUnion(strapId, key, fromIso, toIso)
        }.getOrNull().orEmpty()
        if (repoRows.isNotEmpty()) return@withContext repoRows
        val computedId = repo.computedDeviceId(strapId)
        runCatchingCancellable { CoreStoredInputs.metricSeries(computedId, key, fromIso, toIso) }.getOrNull().orEmpty()
    }

    suspend fun readHrBucketsForNights(
        context: Context,
        strapId: String,
        windows: List<LongRange>,
        bucketWidthSec: Long,
    ): CoreResult<List<List<HrBucket>>, CoreStoreError> = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext CoreResult.Err(CoreStoreError.Refused)
        readNightBuckets(strapId, windows, bucketWidthSec)
    }

    suspend fun readRepoHrBucketsUnion(
        repo: WhoopRepository,
        strapId: String,
        fromSec: Long,
        toSec: Long,
        bucketSec: Long,
    ): List<HrBucket> = withContext(Dispatchers.IO) {
        runCatchingCancellable { repo.hrBucketsUnion(strapId, fromSec, toSec, bucketSec) }.getOrDefault(emptyList())
    }

    suspend fun readRepoDismissedDetected(
        repo: WhoopRepository,
        strapId: String,
    ): List<DismissedWorkout> = withContext(Dispatchers.IO) {
        runCatchingCancellable { repo.dismissedDetectedUnion(strapId) }.getOrDefault(emptyList())
    }

    suspend fun readRepoDismissedSleepsUnion(
        repo: WhoopRepository,
        strapId: String,
    ): List<DismissedSleep> = withContext(Dispatchers.IO) {
        runCatchingCancellable { repo.dismissedSleepsUnion(strapId) }.getOrDefault(emptyList())
    }

    internal suspend fun editProjectedSleepOutcome(
        ref: NightRef?,
        start: Long,
        end: Long,
        method: String,
        motionAwareWake: Boolean,
        writer: CoreWrite = CoreWrite(),
        unavailableMessage: String,
    ): String? = withContext(Dispatchers.IO) {
        if (ref == null || !ref.valid) return@withContext unavailableMessage
        runCatchingCancellable {
            if (writer.editSleep(ref, start, end, method, motionAwareWake) > 0) null else unavailableMessage
        }.getOrElse { CoreRecord.sentence(CoreRecord.Kind.NIGHT, it) }
    }

    internal suspend fun editProjectedSleepOutcome(
        ref: NightRef?,
        start: Long,
        end: Long,
        method: String,
        motionAwareWake: Boolean,
        rawWriter: ((String, String) -> String?)?,
        unavailableMessage: String,
    ): String? = editProjectedSleepOutcome(
        ref = ref,
        start = start,
        end = end,
        method = method,
        motionAwareWake = motionAwareWake,
        writer = rawWriter?.let(::CoreWrite) ?: CoreWrite(),
        unavailableMessage = unavailableMessage,
    )

    /** Sets a corrected night back to how it was first recorded: null, or one sentence for why it could not. */
    internal suspend fun undoSleepEdit(ref: NightRef): String? = runCatchingCancellable {
        CoreRecord.write("sleep.undoEdit", JSONObject().put("nightRef", ref.toJson()))
    }.exceptionOrNull()?.let { CoreRecord.sentence(CoreRecord.Kind.NIGHT, it) }

    internal suspend fun deleteProjectedSleepRows(
        ref: NightRef?,
        rawWriter: ((String, String) -> String?)? = null,
    ): List<SleepSession> = withContext(Dispatchers.IO) {
        if (ref == null || !ref.valid) return@withContext emptyList()
        val writer = rawWriter?.let(::CoreWrite) ?: CoreWrite()
        runCatchingCancellable { writer.deleteSleep(ref) }.getOrDefault(emptyList())
    }

    /**
     * The effort the wearer gave the activity of [sport] that starts at [startTs], 1 to 10; null when there is none or it cannot
     * be read. Without a sport it can be that of another activity with the same start.
     */
    suspend fun readWorkoutRating(startTs: Long, sport: String? = null): Int? = runCatchingCancellable {
        CoreRecord.ask("workout.readRating", JSONObject().put("startTs", startTs).apply { sport?.let { put("sport", it) } })?.getDouble("rpe")?.let { Math.round(it).toInt() }
    }.getOrNull()

    // ---- Biohack / PK / Healthspan Reads (Off-Main) ----

    suspend fun readCaffeineDoses(
        context: Context,
        startSec: Long,
        endSec: Long,
    ): List<Pair<Long, Double?>> = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext emptyList()
        runCatchingCancellable {
            (BiohackStoreProvider.openOrNull(context, "the caffeine doses") ?: return@runCatchingCancellable emptyList())
                .listDosesInWindow(startSec * 1000L, endSec * 1000L, ClinicalCatalog.CAFFEINE.id)
                // The stored mg of a dose in IU or mL, or of no recorded amount, is 0: that is no amount.
                .map { it.takenAtEpochSec to it.doseMg.takeIf { mg -> mg > 0.0 } }
        }.getOrDefault(emptyList())
    }

    suspend fun readDosesForWindow(
        context: Context,
        startSec: Long,
        endSec: Long,
    ): List<DoseEvent> = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext emptyList()
        runCatchingCancellable {
            BiohackStoreProvider.openOrNull(context, "the dose window")?.dosesForWindow(startSec, endSec).orEmpty()
        }.getOrDefault(emptyList())
    }

    suspend fun readDosesByLogicalWindow(
        context: Context,
        firstDay: LocalDate,
        lastDay: LocalDate,
        zone: ZoneId,
    ): NavigableMap<LocalDate, List<DoseEvent>> = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext TreeMap()
        val startSec = LogicalDay.start(firstDay, zone)
        val endSec = LogicalDay.window(lastDay, zone).last
        val doses = runCatchingCancellable {
            PkSnapshotLoader.create(context)?.loadDosesForWindow(startSec, endSec).orEmpty()
        }.getOrDefault(emptyList())
        groupDosesByLogicalDay(doses, zone)
    }

    val biohackRevision: StateFlow<Long>
        get() = com.noop.biohack.BiohackMutationSignal.generation

    suspend fun readChartDoseMarks(
        context: Context,
        firstDay: LocalDate,
        lastDay: LocalDate,
        zone: ZoneId,
    ): com.noop.domain.ChartDoseMarks? = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext null
        runCatchingCancellable {
            val startSec = firstDay.atStartOfDay(zone).toEpochSecond()
            val endSec = lastDay.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
            val loader = PkSnapshotLoader.create(context) ?: return@runCatchingCancellable null
            val byDay = com.noop.domain.groupDosesByLocalDay(loader.loadDosesForWindow(startSec, endSec), zone)
            val steps = if (byDay.isEmpty()) emptyList() else {
                val windowDays = (lastDay.toEpochDay() - firstDay.toEpochDay() + 1).toInt().coerceAtLeast(1)
                loader.loadMultiWeekStepMarkers(windowDays = windowDays, endDay = lastDay, zone = zone).markers
            }
            com.noop.domain.ChartDoseMarks(firstDay, lastDay, byDay, steps)
        }.getOrNull()
    }

    suspend fun readMultiWeekStepMarkers(
        context: Context,
        windowDays: Int,
        endDay: LocalDate,
        zone: ZoneId,
    ): List<PkStepMarker> = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext emptyList()
        runCatchingCancellable {
            PkSnapshotLoader.create(context)
                ?.loadMultiWeekStepMarkers(windowDays = windowDays, endDay = endDay, zone = zone)
                ?.markers.orEmpty()
        }.getOrDefault(emptyList())
    }

    data class MetricExposureBundle(
        val stepMarkers: PkMultiWeekStepMarkersSnapshot? = null,
        val overlay: PkOverlaySnapshot? = null,
    )

    suspend fun readMetricExposureBundle(
        context: Context,
        windowDays: Int,
        endDay: LocalDate,
        zone: ZoneId,
        pickCompoundId: (List<DoseEvent>) -> String?,
    ): MetricExposureBundle = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext MetricExposureBundle()
        val loader = PkSnapshotLoader.create(context) ?: return@withContext MetricExposureBundle()
        val markers = runCatchingCancellable {
            loader.loadMultiWeekStepMarkers(windowDays = windowDays, endDay = endDay, zone = zone)
        }.getOrNull()
        val compoundId = markers?.markers?.lastOrNull()?.compoundId
            ?: runCatchingCancellable {
                val startSec = endDay.minusDays(windowDays.toLong() + 14L).atStartOfDay(zone).toEpochSecond()
                val endSec = endDay.plusDays(1L).atStartOfDay(zone).toEpochSecond()
                pickCompoundId(BiohackStoreProvider.openOrNull(context, "the exposure")?.dosesForWindow(startSec, endSec).orEmpty())
            }.getOrNull()
        val overlay = compoundId?.let { cid ->
            runCatchingCancellable {
                loader.loadBiometricOverlay(
                    compoundId = cid,
                    endDay = endDay,
                    windowDays = windowDays,
                )
            }.getOrNull()
        }
        MetricExposureBundle(stepMarkers = markers, overlay = overlay)
    }

    suspend fun readPreSleepContext(
        context: Context,
        nightStartSec: Long,
        nightEndSec: Long,
        day: LocalDate,
        zone: ZoneId,
    ): PkPreSleepContextSnapshot? = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext null
        runCatchingCancellable {
            PkSnapshotLoader.create(context)?.loadPreSleepContext(
                nightStartEpochSec = nightStartSec,
                nightEndEpochSec = nightEndSec,
                day = day,
                zone = zone,
            )
        }.getOrNull()
    }

    data class DoseHistoryBundle(
        val compound: PkCompoundSpec?,
        val doses: List<DoseEvent>,
        val overlay: PkOverlaySnapshot?,
        val overlayFailed: Boolean,
    )

    suspend fun readPreviousDoseHistory(
        context: Context,
        doseId: String,
        zone: ZoneId,
    ): DoseHistoryBundle? = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext null
        val loader = PkSnapshotLoader.create(context) ?: return@withContext null
        val (compound, doses) = loader.loadDoseHistory(doseId) ?: return@withContext null
        val anchor = doses.firstOrNull { it.id == doseId } ?: return@withContext null
        val day = com.noop.domain.nightAfterDose(anchor.takenAtEpochSec, zone)
        var overlayFailed = false
        val overlay = compound?.let {
            runCatchingCancellable {
                loader.loadBiometricOverlay(it.id, day, windowDays = 30)
            }.onFailure { overlayFailed = true }.getOrNull()
        }
        DoseHistoryBundle(compound = compound, doses = doses, overlay = overlay, overlayFailed = overlayFailed)
    }

    suspend fun readHealthspanGateState(context: Context): Pair<Boolean, Boolean> = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext false to false
        val feature = runCatchingCancellable { CoreFeatures.healthspan(context) }.getOrDefault(false)
        val hasWeeks = runCatchingCancellable { CoreAgeLess.snapshot(context)?.weeks?.isNotEmpty() == true }.getOrDefault(false)
        feature to hasWeeks
    }

    internal suspend fun readNamedWeekSources(
        context: Context,
        range: NamedWeekRange,
        today: LocalDate,
        includeDoses: Boolean,
    ): NamedWeekSources = com.noop.data.readNamedWeekSources(context, range, today, includeDoses)

    suspend fun readWakeDateNights(date: LocalDate, zone: ZoneId): List<CoreReadNight> = withContext(Dispatchers.IO) {
        com.noop.data.readWakeDateNights(date, zone)
    }

    suspend fun readMovedNightDate(startTs: Long, endTs: Long, selectedDate: LocalDate, zone: ZoneId): LocalDate? =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                CoreRead.nights(startTs, endTs).firstOrNull {
                    it.startTs < endTs && it.endTs > startTs && it.wakeDate(zone) != selectedDate
                }?.wakeDate(zone)
            }.getOrNull()
        }

    suspend fun refreshProfileHrMax(context: Context): Int? = withContext(Dispatchers.IO) {
        ProfileStore.from(context.applicationContext).refreshHrMax()?.bpm?.takeIf { it > 0 }
    }

    suspend fun readHealthConnectMetricSeries(
        repo: WhoopRepository,
        deviceId: String,
        key: String,
        fromIso: String,
        toIso: String,
    ): List<MetricSeriesRow> = withContext(Dispatchers.IO) {
        runCatchingCancellable { repo.metricSeries(deviceId, key, fromIso, toIso) }
            .getOrNull().orEmpty().ifEmpty {
                if (CoreStoredInputs.owns(deviceId)) {
                    runCatchingCancellable { CoreStoredInputs.metricSeries(deviceId, key, fromIso, toIso) }
                        .getOrNull().orEmpty()
                } else {
                    emptyList()
                }
            }
    }

    suspend fun readBunkMotionSummary(
        context: Context,
        repo: WhoopRepository,
        device: String,
        day: LocalDate,
        zone: ZoneId,
    ): MotionNight? = withContext(Dispatchers.IO) {
        if (isSampleMode(context)) return@withContext null
        CoreRead.open(context)
        val request = MotionNightEpochsRequest(DeviceId(device), com.noop.core.LogicalDay(day), zone)
        val epochs = StorePort.motionNightEpochs(request).requireStore().value.map {
            SleepEpoch(it.start, it.end)
        }
        if (epochs.isEmpty()) return@withContext null
        val gravity = repo.gravitySamplesForDevice(device, epochs.minOf { it.start }, epochs.maxOf { it.endExclusive }, Int.MAX_VALUE)
        BunkModeMotionProxy.summarize(gravity.map { WristGravity(it.ts, it.x, it.y, it.z) }, epochs)
    }
}
