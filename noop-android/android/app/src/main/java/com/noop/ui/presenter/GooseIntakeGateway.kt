package com.noop.ui.presenter

import com.noop.core.CorePk
import com.noop.domain.GooseSessionClocks
import com.noop.food.mealRemovalReceipt
import com.noop.biohack.captureWindowSec
import android.content.Context
import com.noop.alarm.PlannedBedtime
import com.noop.NoopApplication
import com.noop.ProcessSampleDose
import com.noop.ProcessSampleFood
import com.noop.ProcessWriterAdmission
import com.noop.biohack.BiohackStore
import com.noop.biohack.JournalResult
import com.noop.biohack.orSay
import com.noop.biohack.SAMPLE_BODY
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreBodyContext
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.biohack.pk.DoseUnit
import com.noop.ui.biohack.offeredUnits
import com.noop.data.DailyMetric
import com.noop.data.DueReads
import com.noop.data.GooseStoreGateway
import com.noop.data.LocalBiometricHistoryProvenance
import com.noop.data.ToolsAndMoreStore
import com.noop.domain.logicalDay
import com.noop.ui.AppViewModel
import com.noop.ui.biohack.CoreFoodIntakeBackend
import com.noop.ui.biohack.DoseLoggerLoadedSnapshot
import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.IntakeFoodBackend
import com.noop.ui.biohack.IntakeStagingReducer
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.pendingIntakeReceipts
import com.noop.ui.biohack.resolveCanonicalPkCompoundId
import com.noop.food.prepareStagedItemsForCommitOffMain
import com.noop.biohack.AndroidPkTelemetrySource
import com.noop.ui.capture.CaptureOption
import com.noop.ui.today.DueRows
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.SampleDayFixture
import com.noop.ui.capture.PkLastDoseMemory
import com.noop.ui.capture.PkLastDoseMemoryResolver
import com.noop.biohack.skippedScheduleSlots
import com.noop.ui.today.SamplePkTelemetrySource
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * UI sample/intake orchestration delegating all Core/SQLite/BiohackStore access to
 * [com.noop.data.GooseStoreGateway] and [com.noop.data.ToolsAndMoreStore].
 */
internal object GooseIntakeGateway {

    fun assertLiveReversalAllowed(store: BiohackStore, food: IntakeFoodBackend): String? =
        if (food is CoreFoodIntakeBackend && GooseStoreGateway.isLiveBioStoreInSampleMode(store, NoopApplication.instanceOrNull())) {
            "Sample Mode cannot reverse into live storage."
        } else if (GooseStoreGateway.isLiveBioStoreInSampleMode(store, NoopApplication.instanceOrNull())) {
            "Sample Mode cannot reverse into live storage."
        } else {
            null
        }

    suspend fun readPendingRecoveryReceipts(appContext: Context): JournalResult<List<UndoableCommitReceipt>> =
        withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
            if (GooseSampleSandbox.isSampleActive(appContext)) return@withContext JournalResult.Done(emptyList())
            val food = CoreFoodIntakeBackend(appContext)
            // Before the pending rows are read: the core finishes what a stop left of the meals' doses. Twice is harmless.
            val removed = GooseStoreGateway.readBiohackStore(appContext, "removed meals") { store ->
                val zone = GooseSessionClocks.current().zone
                GooseStoreGateway.settleMealDosesAtStart(appContext).map {
                    val day = com.noop.domain.logicalDay(Instant.ofEpochMilli(it.madeAtMs).atZone(zone)).toString()
                    mealRemovalReceipt(it, day, store, food, zone, Dispatchers.IO)
                }
            }
            val pending = GooseStoreGateway.readPendingRecovery(appContext) { store, io ->
                pendingIntakeReceipts(store, food, GooseSessionClocks.current().nowMs(), io = io)
            }
            when {
                removed is JournalResult.Done && pending is JournalResult.Done -> JournalResult.Done(removed.value + pending.value)
                removed == JournalResult.Shut || pending == JournalResult.Shut -> JournalResult.Shut
                else -> JournalResult.Failed
            }
        }

    suspend fun readDismissedScheduleSlots(context: Context): Set<String>? =
        withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
            if (GooseSampleSandbox.isSampleActive(context)) {
                return@withContext NoopApplication.writerAdmissionOrNull(context)?.sampleSession?.value?.dismissedScheduleSlots
            }
            runCatchingCancellable {
                val store = GooseStoreGateway.biohackStoreBlocking(context, "skipped doses") ?: return@runCatchingCancellable null
                store.skippedScheduleSlots()
            }.getOrNull()
        }

    suspend fun readLocalHistoryProvenance(
        context: Context,
        viewModel: AppViewModel,
        recentDays: List<DailyMetric>,
    ): LocalBiometricHistoryProvenance = withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
        if (GooseSampleSandbox.isSampleActive(context)) return@withContext LocalBiometricHistoryProvenance()
        ToolsAndMoreStore.readLocalBiometricHistoryProvenance(
            context = context,
            handle = viewModel.repoHandle,
            activeStrapId = viewModel.activeStrapId,
            recentDays = recentDays,
        )
    }

    /** Null when the journal does not open or could not be read: the form has asked for nothing yet, and may ask again. */
    suspend fun seedInitialCompoundOffMain(
        context: Context,
        initialCompoundId: String,
    ): Pair<PkCompoundSpec?, Map<String, PkLastDoseMemory>>? = withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
        if (GooseSampleSandbox.isSampleActive(context)) {
            seedInitialCompound(context, GooseSampleSandbox.fixtureFor(context).biohackStore, initialCompoundId)
        } else {
            GooseStoreGateway.readBiohackStore(context, "the dose form") { seedInitialCompound(context, it, initialCompoundId) }.orNull()
        }
    }

    private fun seedInitialCompound(
        context: Context,
        bioStore: BiohackStore,
        initialCompoundId: String,
    ): Pair<PkCompoundSpec?, Map<String, PkLastDoseMemory>> {
        val all = (CorePk.catalog(context) + bioStore.listCustomCompounds())
            .distinctBy { it.id.lowercase(Locale.US) }
        val id = resolveCanonicalPkCompoundId(initialCompoundId, all)
        val spec = all.firstOrNull { it.id.equals(id ?: initialCompoundId, ignoreCase = true) }
        val memory = if (spec != null) {
            PkLastDoseMemoryResolver.resolveMap(bioStore.recentDoses(60), listOf(spec))
        } else {
            emptyMap()
        }
        return spec to memory
    }

    suspend fun loadDoseLoggerSnapshot(
        context: Context,
        selectedDate: LocalDate,
        dayKey: String,
        zone: ZoneId,
    ): JournalResult<DoseLoggerLoadedSnapshot> = withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
        if (dayKey != selectedDate.toString()) return@withContext JournalResult.Failed
        if (GooseSampleSandbox.isSampleActive(context)) {
            val fixture = GooseSampleSandbox.fixtureFor(context, selectedDate, zone)
            return@withContext JournalResult.Done(doseLoggerSnapshot(context, selectedDate, dayKey, zone, fixture.biohackStore, fixture))
        }
        runCatchingCancellable { GooseStoreGateway.openCoreReadBlocking(context) }
        GooseStoreGateway.readBiohackStore(context, "the dose form") { store ->
            doseLoggerSnapshot(context, selectedDate, dayKey, zone, store, sampleFixture = null)
        }
    }

    private suspend fun doseLoggerSnapshot(
        context: Context,
        selectedDate: LocalDate,
        dayKey: String,
        zone: ZoneId,
        bioStore: BiohackStore,
        sampleFixture: SampleDayFixture?,
    ): DoseLoggerLoadedSnapshot {
        val sampleActive = sampleFixture != null
        val allCompounds = (CorePk.catalog(context) + bioStore.listCustomCompounds())
            .distinctBy { it.id.lowercase(Locale.US) }
        val dayWindow = captureWindowSec(selectedDate, zone)
        val todayDoses = bioStore.dosesForWindow(dayWindow.first, dayWindow.last)
        val recent60 = bioStore.recentDoses(60)
        val nowSec = GooseSessionClocks.current().nowSec()
        // From 45 days before the chosen day, or before today when that is earlier: a dose of a past day has its own doses before it.
        val lookbackDoses = bioStore.dosesForWindow(minOf(nowSec, dayWindow.first) - 45L * 86_400L, nowSec + 86_400L)
        val activeSchedules = bioStore.activeSchedules()
        // The due shortcuts are the core's slots. Unreadable, the sheet opens without them: any dose can still be logged.
        val due = runCatchingCancellable {
            if (sampleActive) DueRows.sample(bioStore, allCompounds, nowSec, zone) else DueReads.load(context, allCompounds, nowSec, zone)
        }.getOrNull()?.let { DueRows.suggestions(it, activeSchedules, zone) }.orEmpty()
        // The one body every PK surface models this wearer on, or the sample persona's declared one.
        val bodyContext = if (sampleActive) {
            SAMPLE_BODY
        } else {
            CoreBodyContext.forPk(context).forCurves()
        }
        val mealEpochs = if (sampleFixture != null) {
            sampleFixture.dayForIso(dayKey)?.foodDay?.meals?.map { it.start }.orEmpty()
        } else {
            runCatchingCancellable { GooseStoreGateway.readFoodDayMealsBlocking(dayKey).flatMap { meal -> meal.entries.map { it.loggedAt } } }.getOrNull().orEmpty()
        }
        val metabolic = bioStore.metabolicLog(dayKey)
        val measuredOnset = if (sampleFixture != null) {
            SamplePkTelemetrySource(sampleFixture).readNocturnalSleepAndHr(selectedDate, zone)?.sleepStartEpochSec
        } else {
            runCatchingCancellable {
                AndroidPkTelemetrySource(context).readNocturnalSleepAndHr(selectedDate, zone)?.sleepStartEpochSec
            }.getOrNull()
        }
        val bedtime = if (sampleFixture == null) PlannedBedtime.of(context, selectedDate, zone, metabolic?.bedtimeEpochSec).known else metabolic?.bedtimeEpochSec

        return DoseLoggerLoadedSnapshot(
            initialized = true,
            allCompounds = allCompounds,
            deletedCompoundIds = bioStore.deletedCompoundIds(),
            stackItems = bioStore.listStack(),
            savedPresets = bioStore.listPresets(),
            inventoryByCompoundId = bioStore.listInventory().associateBy { it.compoundId.lowercase(Locale.US) },
            overrides = bioStore.listCompoundOverrides().associateBy { it.compoundId.lowercase(Locale.US) },
            dueSchedules = due,
            activeScheduleCompoundIds = activeSchedules.mapTo(mutableSetOf()) { it.compoundId },
            todayDoses = todayDoses,
            recentCompoundIds = recent60.map { it.compoundId.lowercase(Locale.US) }.toSet(),
            lastDoseMemory = PkLastDoseMemoryResolver.resolveMap(recent60, allCompounds),
            plannedBedtimeEpochSec = bedtime,
            bodyContext = bodyContext,
            mealEpochsSec = mealEpochs,
            lookbackDoses = lookbackDoses,
            measuredOnsetEpochSec = measuredOnset,
            lastMealEpochSec = metabolic?.lastMealEpochSec?.takeIf { it > 0L },
        )
    }

    /** What the core would refuse of [drafts] if they were saved now (`biohack.stackShortfalls`). */
    suspend fun stackShortfalls(
        context: Context, drafts: List<com.noop.core.CoreBiohack.DoseDraftWire>, nowMs: Long,
    ): com.noop.core.CoreBiohack.StackShortfallsResponse = withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
        GooseStoreGateway.biohackStoreOrShut(context).stackShortfalls(drafts, nowMs)
    }

    /**
     * The unit a form must change to, or null when [unit] may stay: the core gives it for [compoundId], alone or with one of
     * its vials, or the core has no answer for the compound.
     */
    suspend fun unitToReplaceWith(context: Context, compoundId: String, unit: DoseUnit, zone: ZoneId): DoseUnit? =
        withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
            val store = GooseStoreGateway.biohackStoreBlocking(context, "the unit a form needs") ?: return@withContext null
            val alone = store.offeredUnits(compoundId) ?: return@withContext null
            if (unit in alone.units) return@withContext null
            val nowSec = GooseSessionClocks.current().nowSec()
            val vials = runCatchingCancellable {
                com.noop.core.CoreBiohack.vialBench(
                    dbPath = com.noop.core.CoreBiohack.defaultDbPath(context.applicationContext),
                    zone = com.noop.core.CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec)),
                    nowEpochSec = nowSec,
                    compoundId = compoundId,
                ).lots.map { it.id }
            }.getOrDefault(emptyList())
            alone.own.takeUnless { store.offeredUnits(compoundId, vials)?.units?.contains(unit) == true }
        }

    suspend fun commitStagedIntake(
        context: Context,
        items: List<StagedIntakeItem>,
        epochSec: Long,
        mealSlot: String?,
        zone: ZoneId,
        namedStack: String?,
        replay: Boolean = false,
        groupDoses: Boolean = false,
    ): Result<UndoableCommitReceipt> {
        val admission = NoopApplication.writerAdmissionOrNull(context)
        val session = admission?.intakeSession()
        val staged = items.toList()
        return withContext(Dispatchers.IO + GooseSessionClocks.element()) {
            runCatchingCancellable {
                val logicalDayKey = logicalDay(Instant.ofEpochSecond(epochSec).atZone(zone)).toString()
                if (admission != null && session != null) {
                    val generation = session.generation
                    check(admission.isGenerationCurrent(generation)) { "The logging session changed." }
                    if (session.sample) return@runCatchingCancellable commitSample(
                        admission, generation, staged, epochSec, mealSlot, logicalDayKey,
                    )
                }
                val preparedItems = prepareStagedItemsForCommitOffMain(context, staged)
                val bioStore = GooseStoreGateway.biohackStoreOrShut(context)
                val foodBackend = CoreFoodIntakeBackend(context.applicationContext)
                val stagedDoses = staged.filterIsInstance<StagedIntakeItem.Dose>()
                IntakeCommitExecutor.commit(
                    items = preparedItems,
                    takenAtEpochSec = epochSec,
                    dayKey = logicalDayKey,
                    mealSlot = mealSlot,
                    biohackStore = bioStore,
                    foodBackend = foodBackend,
                    zone = zone,
                    namedStack = namedStack,
                    replay = replay,
                    groupDoses = groupDoses,
                ).also { receipt ->
                    if (namedStack != null) {
                        CaptureOption.savePreset(receipt, namedStack, stagedDoses, epochSec, bioStore, Dispatchers.IO)
                    }
                }
            }
        }
    }

    private suspend fun commitSample(
        admission: ProcessWriterAdmission, generation: Long, items: List<StagedIntakeItem>,
        epochSec: Long, mealSlot: String?, logicalDayKey: String,
    ): UndoableCommitReceipt {
        val doses = mutableListOf<ProcessSampleDose>()
        val foods = mutableListOf<ProcessSampleFood>()
        for (item in items) {
            when (item) {
                is StagedIntakeItem.Dose -> {
                    val totalQty = item.totalQuantity
                    val amountMg = if (totalQty.unit.family == UnitFamily.MASS) totalQty.toCanonical() else totalQty.amount
                    doses += ProcessSampleDose(
                        id = "",
                        compoundId = item.compoundSpec.id,
                        label = item.enteredName ?: item.compoundSpec.name,
                        amountMg = amountMg,
                        takenAtEpochSec = epochSec,
                        doseAmount = totalQty.amount,
                        doseUnitWire = totalQty.unit.symbol,
                        routeWire = item.route.name,
                        formulationWire = item.formulation.name,
                        fedStateWire = item.fedState.name,
                        halfLifeHours = item.compoundSpec.halfLifeHours,
                        overrideHalfLifeHours = item.overrideHalfLifeHours,
                        doseUnknown = item.doseUnknown,
                        note = item.note,
                        scheduleId = item.scheduleId,
                        scheduleSlotKey = item.scheduleSlotKey,
                    )
                }
                is StagedIntakeItem.Food -> {
                    val totalGrams = requireNotNull(item.totalGrams) { "Sample food requires a measured weight." }
                    val factor = item.count.toDouble()
                    val per100 = item.item?.per100g.orEmpty()
                    val ratio = totalGrams / 100.0
                    val kcal = item.quickKcal?.times(factor) ?: ((per100["energy_kcal"] ?: 0.0) * ratio)
                    val proteinG = item.quickProteinG?.times(factor) ?: ((per100["protein_g"] ?: 0.0) * ratio)
                    val carbsG = item.quickCarbsG?.times(factor) ?: ((per100["carbs_g"] ?: 0.0) * ratio)
                    val fatG = item.quickFatG?.times(factor) ?: ((per100["fat_g"] ?: 0.0) * ratio)
                    foods += ProcessSampleFood(
                        id = "",
                        name = item.item?.name ?: item.label,
                        grams = totalGrams,
                        kcal = kcal,
                        proteinG = proteinG,
                        carbsG = carbsG,
                        fatG = fatG,
                        loggedAtEpochSec = epochSec,
                        mealSlot = mealSlot,
                    )
                }
            }
        }
        val summary = IntakeStagingReducer.formatCommittedSummaryLabel(items)
        currentCoroutineContext().ensureActive()
        val batch = admission.appendSampleIntake(generation, doses, foods).orSay { "Sample intake could not be recorded." }
        val receipt = UndoableCommitReceipt(
            receiptId = "sample_rcpt_${UUID.randomUUID()}",
            dayKey = logicalDayKey,
            committedAtEpochMs = GooseSessionClocks.current().nowMs(),
            summaryLabel = summary,
            insertedDoseIds = batch.doseIds,
            insertedFoodIds = batch.foodIds,
        )
        receipt.boundRollback = { now, enforce ->
            if (enforce && !receipt.isUndoWindowOpen(now)) {
                IntakeUndoResult.WindowExpired
            } else when (batch.undo()) {
                ProcessWriterAdmission.SampleUndo.Changed ->
                    IntakeUndoResult.Failed("The sample log has changed.", isChangedSince = true)
                ProcessWriterAdmission.SampleUndo.AlreadyUndone -> IntakeUndoResult.AlreadyUndone
                ProcessWriterAdmission.SampleUndo.Removed -> {
                    CoreReaderState.noteDoseJournalChanged()
                    CoreReaderState.noteDataChanged()
                    IntakeUndoResult.Undone(batch.doseIds.size, batch.foodIds.size, 0)
                }
            }
        }
        CoreReaderState.noteDataChanged()
        return receipt
    }
}
