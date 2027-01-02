package com.noop.ui.presenter

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.ProcessWriterAdmission.AdmissionResult
import com.noop.biohack.BiohackFileGate
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.SaidRefusal
import com.noop.biohack.format.GooseDraw
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.biohack.saveStudioSchedule
import com.noop.core.CalendarRequest
import com.noop.core.CoreBiohack
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseWire
import com.noop.core.CoreStoreError
import com.noop.core.DeleteRecipeIntent
import com.noop.core.DeleteVialIntent
import com.noop.core.EditorPort
import com.noop.core.EpochSeconds
import com.noop.core.ProgramChange
import com.noop.core.ProgramEditorWireRequest
import com.noop.core.RecipeItemInput
import com.noop.core.SaveRecipeIntent
import com.noop.core.SaveVialIntent
import com.noop.core.StoreFailure
import com.noop.core.StoreUnavailable
import com.noop.core.SupplyContext
import com.noop.core.SupplyHost
import com.noop.core.SupplyReceipt
import com.noop.core.VialDraftInput
import com.noop.core.VialInput
import com.noop.core.VialPreview
import com.noop.core.VialReading
import com.noop.core.WeekZone
import com.noop.core.ZoneTransition
import com.noop.core.changeProgram
import com.noop.core.isInjected
import com.noop.core.programShares
import com.noop.core.requireStore
import com.noop.core.verifySnapshot
import com.noop.data.DoseUnitCode
import com.noop.data.JournalStore
import com.noop.data.StoreBindings
import com.noop.domain.GooseSessionClocks
import com.noop.domain.LogicalDay
import com.noop.domain.ReadContext
import com.noop.readmodel.*
import com.noop.ui.journal.JournalDoses
import com.noop.ui.journal.JournalLevels
import com.noop.ui.today.TodayLevels
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A vial as the journal keeps it. The core's own names (`BiohackJsonCodec.encodeInventoryLot`). */
@Immutable
internal data class StoredVial(
    val id: String, val compoundId: String, val presetId: String? = null, val label: String, val initialAmount: Double, val remainingAmount: Double,
    val unitLabel: String, val diluentMl: Double? = null, val reconstitutedAtEpochSec: Long? = null, val isActiveDraw: Boolean = true,
    val closedAtEpochSec: Long? = null, val lastDayIso: String? = null,
    /** `mayBeOff`: a dose drew on it since it was counted, and nobody can say how much. */
    val note: String? = null,
) {
    val unit: DoseUnit? get() = DoseUnit.entries.firstOrNull { it.name.equals(unitLabel, ignoreCase = true) || it.symbol.equals(unitLabel, ignoreCase = true) }
    val lastDay: LocalDate? get() = lastDayIso?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
}

/** What the core says of one vial: the dose its draw is for, that draw, and how many doses it still gives. */
@Immutable
internal data class VialSupply(
    val lotId: String, val strength: CoreGoose.DrawStrengthDto? = null, val doseAmount: Double? = null, val doseUnit: DoseUnitCode? = null,
    val draw: CoreGoose.SyringeDrawDto? = null, val dosesLeft: Left? = null,
    /** Every running program that draws on it, only when they ask for different doses. */
    val programs: List<Program>? = null,
) {
    /** [useByIso] is there when the last day is what stops it. */
    @Immutable
    data class Left(val count: Int, val limit: String, val useByIso: String? = null) {
        val useBy: LocalDate? get() = useByIso?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    }

    @Immutable
    data class Program(
        val scheduleId: String, val programId: String? = null, val doseAmount: Double, val doseUnit: DoseUnitCode, val draw: CoreGoose.SyringeDrawDto? = null,
    )

    /** Each dose it is asked for, with the draw. One dose with no amount when nothing asks for any. */
    fun doses(vial: String): List<Pair<DoseQuantity?, GooseDraw>> {
        fun drawn(draw: CoreGoose.SyringeDrawDto?): GooseDraw = draw?.let { drawOf(it, vial) }
            ?: GooseFormatter.vialDraw(null, null, vial, strength?.perMl, strength?.let { DoseUnit.valueOf(it.unit.name) } ?: DoseUnit.MG)
        programs?.takeIf { it.isNotEmpty() }?.let { all ->
            return all.map { DoseQuantity(it.doseAmount, DoseUnit.valueOf(it.doseUnit.name)) to drawn(it.draw) }
        }
        val dose = if (doseAmount == null || doseUnit == null) null else DoseQuantity(doseAmount, DoseUnit.valueOf(doseUnit.name))
        return listOf(dose to drawn(draw))
    }
}

/** Every vial there is, with what the core says of each. The twin of `VialsRead` on the iPhone. */
@Immutable
internal data class VialsRead(
    val lots: List<StoredVial>, val supplies: Map<String, VialSupply>, val expired: Set<String>, val low: Set<String>,
    /** The vials a dose can still come out of, the one to use first on top. */
    val open: List<String>,
    val compounds: List<PkCompoundSpec>, val deleted: Set<String>, val recipes: Int, val now: Long,
    val generation: Long, val readOnly: Boolean,
) {
    fun canChange(context: Context): Boolean =
        !readOnly && SupplyReads.vialSource(context) == generation && !GooseSessionClocks.current().capture().isSample

    /** How many compounds a picker offers. One that the user deleted is still in [compounds], for the doses that name it. */
    val offered: Int get() = compounds.count { it.id !in deleted }

    fun spec(id: String): PkCompoundSpec? = JournalLevels.spec(id, compounds)

    /** The vial to use first of those that a dose of this compound can come out of. */
    fun toUse(compoundId: String): StoredVial? = open.firstNotNullOfOrNull { id ->
        lots.firstOrNull { it.id == id && TodayLevels.canonical(it.compoundId) == TodayLevels.canonical(compoundId) }
    }
}

/** One reading and one journal generation per request, including the comparison and detail reads. */
internal data class ProgramSource(
    val generation: Long, val revision: Long, val zone: ZoneId, val editing: DoseSchedule?,
    val lossQuestion: String, val compounds: List<PkCompoundSpec>, val activeCompounds: Set<String>,
)

internal data class ProgramProjection(
    val programs: List<CoreBiohack.ProgramOverviewDto>,
    val schedules: List<CoreGooseWire.ScheduleRecord>,
    val refusal: String?,
    val lossQuestion: String,
)

internal fun decodeProgramProjection(raw: String, request: ProgramEditorWireRequest): ProgramProjection {
    val root = JSONObject(raw)
    fun JSONObject.optional(key: String) = if (isNull(key)) null else getString(key)
    require(root.getLong("revision") == request.revision && root.getLong("nowEpochSec") == request.nowEpochSec)
    require(root.getString("start") == request.start && root.optional("scheduleId") == request.scheduleId)
    val zone = CoreGooseWire.decodeZone(root.getJSONObject("zone"))
    val offset = zone.transitions?.lastOrNull { it.epochSec <= request.nowEpochSec }?.offsetSec ?: zone.offsetSec
    require(offset == request.zoneOffsetSec)
    val programs = root.getJSONArray("programs")
    val schedules = root.getJSONArray("schedules")
    return ProgramProjection(
        List(programs.length()) { index ->
            val row = programs.getJSONObject(index)
            val decoded = CoreBiohack.wire.decodeFromString(CoreBiohack.ProgramOverviewDto.serializer(), row.toString())
            if (decoded.stepState != CoreBiohack.ProgramStepState.OnTime) decoded else {
                val day = row.optional("nextStepDayIso") ?: decoded.stepStateDayIso
                decoded.copy(stepStateDayIso = day?.let { LocalDate.parse(it).toString() })
            }
        },
        List(schedules.length()) { CoreGooseWire.decodeSchedule(schedules.getJSONObject(it)) },
        root.optional("editableReason")?.takeIf(String::isNotBlank), root.getString("lossQuestion"),
    )
}

private class SupplySession(
    private val app: Context,
    val reading: ReadContext,
    private val admission: ProcessWriterAdmission,
    val expectedGeneration: Long,
) : SupplyHost {
    val store = JournalStore.biohackStoreOrShut(app)
    private val handle = JournalStore.biohackStoreHandle(store) ?: throw StoreUnavailable()
    val now = reading.epochSec
    // Only the fixed Sample clock is projection-only. Ordinary Setup Sample has its own writable journal.
    val programWriteGeneration = expectedGeneration.takeUnless { reading.isSample }
    val clock = CoreGooseWire.ZoneRecord.of(reading.zone, reading.instant)
    val path = handle.dbPath
    val specs by lazy { (store.listCustomCompounds() + com.noop.core.CorePk.catalog(app)).distinctBy { it.id } }
    private val deleted by lazy { store.deletedCompoundIds() }

    suspend fun capture() = SupplyContext.capture(
        this, path, handle.generation,
        WeekZone(clock.offsetSec, clock.transitions.orEmpty().map { ZoneTransition(it.epochSec, it.offsetSec) }),
        EpochSeconds(now), com.noop.core.LogicalDay(reading.logicalDay),
    ).requireStore()

    override fun <T> withJournal(block: () -> T): T = BiohackFileGate.journal.swiftSide {
        if (!handle.isLive || handle.ownerContext !== app || admission.isSampleMode) throw StoreFailure(CoreStoreError.Refused)
        if (reading.zone != handle.zoneId || handle.generation != expectedGeneration || !admission.isGenerationCurrent(expectedGeneration)) {
            throw StoreFailure(CoreStoreError.Stale)
        }
        block()
    }

    suspend fun projection(start: String, id: String? = null): Pair<Long, ProgramProjection> {
        val revision = CoreBiohack.journalRevision(path, clock, now)
        val wire = ProgramEditorWireRequest(path, now, reading.zone.id,
            reading.zone.rules.getOffset(reading.instant).totalSeconds, revision, start, id)
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        val result = withJournal {
            // The file gate belongs to this thread. EditorPort performs the call undispatched.
            runBlocking(job ?: kotlin.coroutines.EmptyCoroutineContext) {
                EditorPort.programEditor(wire) { decodeProgramProjection(it, wire) }.requireStore()
            }
        }
        return revision to result
    }

    suspend fun openProgram(schedule: DoseSchedule?, snapshot: SupplyContext): ProgramSource {
        val (revision, projection) = projection(if (schedule == null) "new" else "edit", schedule?.id)
        projection.refusal?.let { throw SaidRefusal(it) }
        if (schedule != null) {
            val projected = projection.schedules.singleOrNull { it.id == schedule.id }
            if (projected == null || projected.compoundId != schedule.compoundId || projected.programId != schedule.programId ||
                (projected.active ?: true) != schedule.active || store.listSchedules().singleOrNull { it.id == schedule.id } != schedule
            ) throw StoreFailure(CoreStoreError.Stale)
        }
        val source = ProgramSource(expectedGeneration, revision, reading.zone, schedule, projection.lossQuestion,
            specs.filter { it.id !in deleted }, projection.schedules.filter { it.active != false }.mapTo(mutableSetOf()) { it.compoundId })
        snapshot.verifySnapshot().requireStore()
        return source
    }

    suspend fun saveProgram(source: ProgramSource, draft: DoseSchedule): String? {
        if (reading.isSample) throw StoreFailure(CoreStoreError.Refused)
        if (source.zone != reading.zone || source.generation != expectedGeneration) throw StoreFailure(CoreStoreError.Stale)
        return when (val result = admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, expectedGeneration) {
            val stored = store.listSchedules().filter { it.id == draft.id }
            val previous = source.editing
            if (previous == null) {
                if (stored.isNotEmpty() || draft.programId == null) throw StoreFailure(CoreStoreError.Stale)
            } else if (stored.singleOrNull() != previous || draft.programId != previous.programId ||
                draft.active != previous.active || draft.compoundId != previous.compoundId
            ) throw StoreFailure(CoreStoreError.Stale)
            val before = store.undoable(now * 1000).mapTo(hashSetOf()) { it.id }
            if (CoreBiohack.journalRevision(path, clock, now) != source.revision) throw StoreFailure(CoreStoreError.Stale)
            currentCoroutineContext().ensureActive()
            store.saveStudioSchedule(draft, reading.zone.id)
            JournalStore.noteDoseJournalChanged()
            // Failure to read back a receipt must never invite a second write.
            com.noop.core.runCatchingCancellable {
                store.undoable(now * 1000).singleOrNull { it.id !in before }?.id
            }.getOrNull()
        }) {
            is AdmissionResult.Executed -> result.value
            is AdmissionResult.RejectedStaleGeneration -> throw StoreFailure(CoreStoreError.Stale)
            is AdmissionResult.RejectedSampleMode, is AdmissionResult.RejectedNestedReentry -> throw StoreFailure(CoreStoreError.Refused)
        }
    }

    override suspend fun admit(block: () -> SupplyReceipt): SupplyReceipt {
        if (reading.isSample) throw StoreFailure(CoreStoreError.Refused)
        val result = admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, expectedGeneration = handle.generation) {
            currentCoroutineContext().ensureActive()
            // Publication belongs to the commit, even if the requesting page goes away during the call.
            val receipt = block()
            if (receipt.changed) {
                BiohackMutationSignal.noteCommitted()
                JournalStore.noteDoseJournalChanged()
            }
            receipt
        }
        return when (result) {
            is AdmissionResult.Executed -> result.value
            is AdmissionResult.RejectedStaleGeneration -> throw StoreFailure(CoreStoreError.Stale)
            is AdmissionResult.RejectedSampleMode, is AdmissionResult.RejectedNestedReentry -> throw StoreFailure(CoreStoreError.Refused)
        }
    }

    override fun catalog() = SupplyCatalog(specs.map { SupplyCompound(it.id, it.name, it.halfLifeHours) }, deleted)

    override fun library(lots: List<InventoryVial>) = CompoundLibraryState(
        compounds = catalog().compounds.filter { it.id !in deleted },
        overrides = store.listCompoundOverrides().associate { TodayLevels.canonical(it.compoundId) to it.overrideHalfLifeHours },
        lastTaken = store.listAllDoses().groupBy { TodayLevels.canonical(it.compoundId) }.mapValues { (_, doses) -> doses.maxOf { it.takenAtEpochSec } },
        vials = lots.groupBy({ TodayLevels.canonical(it.compoundId) }, { it.label }),
    )

    // Preserve the journal's free-text quantities alongside the typed calendar, without retaining store rows.
    var calendarAmounts: Map<String, GooseReadout> = emptyMap()
        private set
    var missedDoses: Map<String, MissedDose> = emptyMap()
        private set

    override fun calendar(request: CalendarRequest): CalendarDetails {
        val only = request.only
        val schedules = store.listSchedules()
        val programs = store.listPrograms().map { ProgramChoice(it.id, it.title, isProgram = true) } +
            schedules.filter { it.programId == null }.map { schedule ->
                ProgramChoice(schedule.id, JournalLevels.spec(schedule.compoundId, specs)?.name ?: "Unknown compound", isProgram = false)
            }
        val answer = store.daySlots(request.from.toString(), request.to.toString(), now)
        val slots = answer.slots.filter { only == null || (if (only.isProgram) it.programId else it.scheduleId) == only.id }
        // Keep the historical step from daySlots. Today's due list can be on another step entirely.
        val byId = schedules.associateBy { it.id }
        val byCompound = specs.associateBy { it.id }
        missedDoses = slots.mapNotNull { slot ->
            if (slot.result != CoreBiohack.SlotResultCode.missed || slot.doseId != null) return@mapNotNull null
            val schedule = byId[slot.scheduleId] ?: return@mapNotNull null
            if (schedule.compoundId != slot.compoundId || schedule.programId != slot.programId || slot.compoundId in deleted) return@mapNotNull null
            val spec = byCompound[slot.compoundId] ?: return@mapNotNull null
            slot.slotKey to MissedDose(slot.copy(loggedByHand = emptyList()), spec, schedule.route, schedule.formulation,
                reading.zone.id, expectedGeneration)
        }.toMap()
        val doses = store.dosesForWindow(
            request.from.minusDays(1).atStartOfDay(reading.zone).toEpochSecond(),
            request.to.plusDays(3).atStartOfDay(reading.zone).toEpochSecond(),
        )
        calendarAmounts = doses.associate { it.id to JournalDoses.amount(it) }
        return CalendarDetails(
            programs,
            slots.map {
                CalendarSlot(it.slotKey, it.scheduleId, it.programId, it.compoundId, LocalDate.parse(it.dayIso),
                    it.dueAtSec, it.amount, SupplyUnit.valueOf(it.unit.name), CalendarResult.valueOf(it.result.name), it.doseId)
            },
            doses.map {
                CalendarDose(
                    it.id, it.compoundId, it.takenAtEpochSec,
                    LogicalDay.of(Instant.ofEpochSecond(it.takenAtEpochSec), it.captureZoneOr(reading.zone)),
                    if (it.doseUnknown) null else it.doseAmount,
                    if (it.doseUnknown) null else SupplyUnit.valueOf(it.doseUnit.name),
                    it.injectionSite, it.utcOffsetSeconds,
                )
            },
            answer.unreadable,
        )
    }

    override suspend fun recipes(): RecipesState {
        val stored = CoreBiohack.stackRecipes(
            CoreBiohack.StackRecipesArgs(dbPath = path, activeOnly = true, zone = clock, nowEpochSec = now),
        ).recipes
        val running = CoreBiohack.programOverview(path, clock, now).count { it.stands == CoreBiohack.ProgramStands.Running }
        val recipes = stored.map { recipe ->
            val doses = CoreBiohack.recipeDoses(path, clock, now, recipe.id, null).doses
            RecipeState(
                recipe.id, recipe.name, recipe.signature, recipe.timingLabel, recipe.defaultHourMin, recipe.active, recipe.pinned,
                recipe.items.map {
                    RecipeItem(it.compoundId, it.doseAmount, SupplyUnit.valueOf(it.doseUnit), it.route, it.formulation,
                        it.presetId, it.timingOffsetMinutes, it.sitePolicy)
                },
                recipe.goneCompoundIds, recipe.compoundNames, doses.map {
                    RecipeDose(it.index, it.compoundId, it.compoundName, it.amount, SupplyUnit.valueOf(it.unit.name),
                        it.route, it.formulation, it.presetId, it.problem?.let { problem -> RecipeProblem.valueOf(problem.name) })
                },
            )
        }
        return RecipesState(recipes, catalog(), running)
    }

    override suspend fun assess(draft: VialInput) = draft.assessVial(now, clock, path)
}

internal suspend fun VialInput.assessVial(now: Long, clock: CoreGooseWire.ZoneRecord, path: String): VialReading {
    val input = CoreBiohack.VialDraft(vialId, compoundId, name, amount, unit?.let { DoseUnit.valueOf(it.name) },
        diluentMl, leftByHand, dose, doseUnit?.let { DoseUnit.valueOf(it.name) }, mixedDayIso, useWithinDays)
    val (answer, encoded) = CoreBiohack.vialPreview(input, now, clock, path)
    val assessment = with(answer) {
        VialAssessment(
            name, nameTakenBy, compoundId, SupplyUnit.valueOf(unit.name), amount, left, drawn, leftBefore,
            leastAmount, strengthPerMl, doseAmount, doseUnit?.let { SupplyUnit.valueOf(it.name) }, DoseOrigin.valueOf(doseFrom.name),
            programScheduleId, programId, programStepLabel, programCount, drawUnits, drawMl, dosesLeft, dosesLeftLimit,
            dosesLeftUseByIso, mixedDayIso, lastDayIso, useWithinDays, compareVialId, compareName, compareStrengthPerMl,
            compareUnitsPerDose, VialQuestion.valueOf(ask.name), missing.map { MissingVialField.valueOf(it.name) },
        )
    }
    return VialReading(assessment, encoded)
}

private fun CoreBiohack.VialDraft.input() = VialInput(
    vialId, compoundId, name, amount, unit?.let { SupplyUnit.valueOf(it.name) }, diluentMl, leftByHand,
    dose, doseUnit?.let { SupplyUnit.valueOf(it.name) }, mixedDayIso, useWithinDays,
)

private fun VialAssessment.host() = CoreBiohack.VialDraftAnswer(
    name, nameTakenBy, compoundId, DoseUnit.valueOf(unit.name), amount, left, drawn, leftBefore,
    leastAmount, strengthPerMl, doseAmount, doseUnit?.let { DoseUnit.valueOf(it.name) }, CoreBiohack.VialDoseFrom.valueOf(doseFrom.name),
    programScheduleId, programId, programStepLabel, programCount, drawUnits, drawMl, dosesLeft, dosesLeftLimit,
    dosesLeftUseByIso, mixedDayIso, lastDayIso, useWithinDays, compareVialId, compareName, compareStrengthPerMl,
    compareUnitsPerDose, CoreBiohack.VialAsk.valueOf(ask.name), missing.map { CoreBiohack.VialMissing.valueOf(it.name) },
)

private fun RecipeState.host() = Recipe(
    CoreBiohack.StackRecipeWire(
        id, name, signature, timingLabel, defaultHourMin, active, pinned, items.map {
            CoreBiohack.StackRecipeItemWire(it.compoundId, it.doseAmount, it.doseUnit.name, it.route, it.formulation,
                it.presetId, it.timingOffsetMinutes, it.sitePolicy)
        }, goneCompoundIds, compoundNames,
    ),
    doses.map {
        CoreBiohack.RecipeDoseWire(it.index, it.compoundId, it.compoundName, it.amount, DoseUnitCode.valueOf(it.unit.name),
            it.route, it.formulation, it.presetId, it.problem?.let { problem -> CoreBiohack.RecipeProblemWire.valueOf(problem.name) })
    },
)

private fun VialStrength.host() = CoreGoose.DrawStrengthDto(perMl, DoseUnitCode.valueOf(unit.name))
private fun VialDraw.host() = CoreGoose.SyringeDrawDto(units, milliliters, concentrationMgPerMl, strength?.host(), lotId, lotLabel)

private fun VialListState.host(session: SupplySession) = VialsRead(
    lots.map {
        StoredVial(it.id, it.compoundId, it.presetId, it.label, it.initialAmount, it.remainingAmount, it.unitLabel,
            it.diluentMl, it.reconstitutedAtEpochSec, it.isActiveDraw, it.closedAtEpochSec, it.lastDayIso, it.note)
    },
    supplies.mapValues { (_, supply) ->
        VialSupply(
            supply.lotId, supply.strength?.host(), supply.doseAmount, supply.doseUnit?.let { DoseUnitCode.valueOf(it.name) },
            supply.draw?.host(), supply.dosesLeft?.let { VialSupply.Left(it.count, it.limit, it.useByIso) },
            supply.programs?.map {
                VialSupply.Program(it.scheduleId, it.programId, it.doseAmount, DoseUnitCode.valueOf(it.doseUnit.name), it.draw?.host())
            },
        )
    },
    expired, low, open, session.specs, catalog.deleted, recipes, now, session.expectedGeneration, session.reading.isSample,
)

internal object SupplyReads {
    private val supplyPort = StoreBindings.open().supply

    @Composable
    fun revisions(): Pair<Long, Long> =
        BiohackMutationSignal.generation.collectAsStateWithLifecycle().value to
            JournalStore.coreDataRevisions.collectAsStateWithLifecycle().value

    /** Only display projections may use the dedicated Sample journal with its file clock. */
    private suspend fun <T> readOnly(
        context: Context, zone: ZoneId, now: Long? = null,
        block: suspend SupplySession.(SupplyContext) -> T,
    ): T = scoped(context, zone, now, projection = true, block = block)

    private suspend fun <T> scoped(
        context: Context, zone: ZoneId, now: Long? = null, projection: Boolean = false,
        block: suspend SupplySession.(SupplyContext) -> T,
    ): T {
        val app = context.applicationContext ?: context
        val admission = NoopApplication.writerAdmissionOrNull(app) ?: throw StoreUnavailable()
        val generation = admission.currentGeneration()
        val clock = GooseSessionClocks.current()
        val captured = clock.capture(zone)
        // The in-memory Sample stand-in has no journal and must never fall through to one.
        if (admission.isSampleMode) throw StoreFailure(CoreStoreError.Refused)
        if (captured.isSample) {
            if (!projection || (app as? NoopApplication)?.isSampleProcess != true ||
                zone != clock.zone || (now != null && now != captured.epochSec)
            ) throw StoreFailure(CoreStoreError.Refused)
        }
        val reading = if (now == null) captured else captured.copy(instant = Instant.ofEpochSecond(now))
        return withContext(Dispatchers.IO + reading.element()) {
            if (!admission.isGenerationCurrent(generation)) throw StoreFailure(CoreStoreError.Stale)
            val session = SupplySession(app, reading, admission, generation)
            session.block(session.capture())
        }
    }

    suspend fun vials(context: Context, zone: ZoneId, now: Long? = null): VialsRead =
        readOnly(context, zone, now) { supplyPort.vials(it).requireStore().host(this) }

    suspend fun programEditor(context: Context, zone: ZoneId, editing: DoseSchedule?): ProgramSource =
        scoped(context, zone) { openProgram(editing, it) }

    suspend fun saveProgram(context: Context, source: ProgramSource, draft: DoseSchedule): String? =
        scoped(context, source.zone) { saveProgram(source, draft) }

    suspend fun programs(context: Context, zone: ZoneId, id: String? = null): ProgramsRead = readOnly(context, zone) { request ->
        val today = request.today.value
        val programs = projection("list").second.programs
        val supply = supplyPort.vials(request).requireStore().host(this)
        val recent = mutableMapOf<String, Double?>()
        val whole = mutableMapOf<String, Double?>()
        val draws = mutableMapOf<String, CoreBiohack.VialDraftAnswer>()
        for (program in programs) {
            if (id != null && program.id != id) continue
            val only = CalendarProgram(program.id, program.title, program.isProgram)
            if (program.taken28.due > 0) recent[program.id] = request.programShares(today.minusDays(27), only).requireStore().recent?.percent
            if (id == null) continue
            val started = LocalDate.parse(program.startedDayIso)
            if (program.takenSoFar.due > 0) whole[program.id] = request.programShares(minOf(started, today), only).requireStore().whole?.percent
            for (dose in program.doses) {
                val vial = supply.toUse(dose.compoundId)?.takeIf { Route.valueOf(dose.route.name).isInjected } ?: continue
                draws[dose.scheduleId] = CoreBiohack.vialDraft(
                    CoreBiohack.VialDraft(vialId = vial.id, dose = dose.amount, doseUnit = DoseUnit.valueOf(dose.unit.name)), now, clock, path,
                )
            }
        }
        val all = if (id != null) null else request.programShares(today.minusDays(27), null).requireStore().recent
        val result = ProgramsRead(
            programs, supply, recent, whole, draws, all,
            writeGeneration = programWriteGeneration,
            // A paused schedule remains editable on the program detail page.
            schedules = if (id == null) emptyList() else store.listSchedules(),
            compounds = if (id == null) emptyList() else supply.compounds.filter { it.id !in supply.deleted },
            overrides = if (id == null) emptyMap() else store.listCompoundOverrides().associateBy { it.compoundId },
        )
        request.verifySnapshot().requireStore()
        result
    }

    suspend fun setProgramActive(context: Context, zone: ZoneId, id: String, active: Boolean): Boolean =
        scoped(context, zone) { it.changeProgram(id, ProgramChange.Active(active)).requireStore().changed }

    suspend fun endProgram(context: Context, zone: ZoneId, id: String): Boolean =
        scoped(context, zone) { it.changeProgram(id, ProgramChange.End).requireStore().changed }

    suspend fun deleteProgram(context: Context, zone: ZoneId, id: String, isProgram: Boolean): Boolean =
        scoped(context, zone) {
            it.changeProgram(id, if (isProgram) ProgramChange.Delete else ProgramChange.DeleteSchedule).requireStore().changed
        }

    suspend fun calendar(context: Context, zone: ZoneId, month: YearMonth, only: CalendarProgram?): CalendarRead =
        readOnly(context, zone) {
            val state = supplyPort.calendar(CalendarRequest(it, month.atDay(1), month.atEndOfMonth(), only)).requireStore()
            CalendarRead(state, calendarAmounts, specs, missedDoses)
        }

    suspend fun compounds(context: Context, zone: ZoneId): CompoundsRead = readOnly(context, zone) {
        val state = supplyPort.compounds(it).requireStore()
        val byId = specs.associateBy { spec -> spec.id }
        CompoundsRead(state.compounds.map { compound -> byId.getValue(compound.id) }, state.overrides, state.lastTaken, state.vials)
    }

    suspend fun saveRecipe(context: Context, zone: ZoneId, id: String, name: String, items: List<CoreBiohack.StackRecipeItemWire>): Boolean {
        val input = items.map {
            RecipeItemInput(it.compoundId, it.doseAmount, SupplyUnit.valueOf(it.doseUnit), it.route, it.formulation,
                it.presetId, it.timingOffsetMinutes, it.sitePolicy)
        }
        return scoped(context, zone) { supplyPort.saveRecipe(SaveRecipeIntent(it, id, name, input)).requireStore().changed }
    }

    suspend fun deleteRecipe(context: Context, zone: ZoneId, id: String): Boolean =
        scoped(context, zone) { supplyPort.deleteRecipe(DeleteRecipeIntent(it, id)).requireStore().changed }

    fun vialSource(context: Context): Long? =
        NoopApplication.writerAdmissionOrNull(context.applicationContext ?: context)?.takeUnless { it.isSampleMode }?.currentGeneration()

    suspend fun vialDraft(context: Context, zone: ZoneId, draft: CoreBiohack.VialDraft, source: Long?): VialTyped = readOnly(context, zone) {
        if (expectedGeneration != source) throw StoreFailure(CoreStoreError.Stale)
        // An ID alone asks the core for the saved vial. Never admit new or edited fields in fixed Sample.
        if (reading.isSample && (draft.vialId.isNullOrBlank() || draft != CoreBiohack.VialDraft(vialId = draft.vialId))) {
            throw StoreFailure(CoreStoreError.Refused)
        }
        val preview = supplyPort.vialDraft(VialDraftInput(it, draft.input())).requireStore()
        val state = preview.state
        if (draft.vialId != null && state.before?.compoundId == null) throw StoreFailure(CoreStoreError.Stale)
        val programs = CoreBiohack.programOverview(path, clock, now)
        it.verifySnapshot().requireStore()
        VialTyped(draft, state.now.host(), state.before?.host(), state.other?.host(), programs, preview.takeUnless { reading.isSample })
    }

    suspend fun saveVial(context: Context, zone: ZoneId, shown: VialTyped) {
        val preview = shown.preview ?: throw StoreFailure(CoreStoreError.Refused)
        // scoped installs a fixed read clock. Keep the session clock for the actual admitted write.
        val session = GooseSessionClocks.current()
        scoped(context, zone) {
            supplyPort.saveVial(SaveVialIntent(it, preview) { EpochSeconds(session.nowSec()) }).requireStore()
        }
    }

    suspend fun deleteVial(context: Context, zone: ZoneId, id: String): Boolean =
        scoped(context, zone) { supplyPort.deleteVial(DeleteVialIntent(it, id)).requireStore().changed }

    suspend fun recipes(context: Context, zone: ZoneId): RecipesRead = readOnly(context, zone) {
        val state = supplyPort.recipes(it).requireStore()
        RecipesRead(state.recipes.map { recipe -> recipe.host() }, specs, state.catalog.deleted, state.programsRunning)
    }
}

/** The core's answer for [draft], with what the form sets beside it. */
@Immutable
internal data class VialTyped(
    val draft: CoreBiohack.VialDraft, val now: CoreBiohack.VialDraftAnswer,
    /** The saved vial before this edit. */
    val before: CoreBiohack.VialDraftAnswer?,
    /** The same dose from the vial that the core compares with. */
    val other: CoreBiohack.VialDraftAnswer?,
    val programs: List<CoreBiohack.ProgramOverviewDto>,
    /** A display-only answer must not turn into a save intent if the session changes. */
    val preview: VialPreview?,
)

/** How every program stands by the core, with what the rows beside them say. The twin of `ProgramsRead` on the iPhone. */
@Immutable
internal data class ProgramsRead(
    val programs: List<CoreBiohack.ProgramOverviewDto>, val supply: VialsRead,
    /** By program, the share of the last 28 days, and since it started. Null when too few were due. */
    val recent: Map<String, Double?>, val whole: Map<String, Double?>,
    /** By schedule, one dose of it from the vial to use first. */
    val draws: Map<String, CoreBiohack.VialDraftAnswer>,
    /** Of every program together. */
    val last28: TakenShare?,
    private val writeGeneration: Long?,
    /** Every stored schedule (`activeOnly = false`, running and paused) when [SupplyReads.programs] is loaded for one program detail. */
    val schedules: List<DoseSchedule> = emptyList(),
    /** Offered non-deleted compounds (custom + catalog) for the detail page's schedule editor. */
    val compounds: List<PkCompoundSpec> = emptyList(),
    /** Active half-life overrides keyed by compound id for the detail page's schedule editor. */
    val overrides: Map<String, PkCompoundOverride> = emptyMap(),
) {
    fun canChange(context: Context): Boolean {
        val generation = writeGeneration ?: return false
        val writer = NoopApplication.writerAdmissionOrNull(context.applicationContext ?: context) ?: return false
        return !writer.isSampleMode && writer.isGenerationCurrent(generation) && !GooseSessionClocks.current().capture().isSample
    }
}

internal typealias CalendarProgram = ProgramChoice
internal typealias CalendarDay = AdherenceDay
internal typealias TakenShare = DoseShare

/** A Calendar selection, without a taken time or a cached vial decision. */
internal data class MissedDose(
    val slot: CoreBiohack.DaySlotWire,
    val spec: PkCompoundSpec,
    val route: Route,
    val formulation: com.noop.biohack.pk.Formulation,
    val zoneId: String,
    val generation: Long,
) {
    val day get() = LocalDate.parse(slot.dayIso)
    val ref get() = CoreBiohack.DoseSlotRefWire(slot.scheduleId, slot.slotKey, slot.programId.orEmpty(), slot.stepIndex)
}

/** A month of doses by the core's own answers. The twin of `CalendarRead` on the iPhone. */
@Immutable
internal data class CalendarRead(
    val state: CalendarState, val amounts: Map<String, GooseReadout>, val compounds: List<PkCompoundSpec>,
    val missed: Map<String, MissedDose>,
) {
    fun spec(id: String): PkCompoundSpec? = JournalLevels.spec(id, compounds)
}

/** Every compound there is, with the user's own half-lives, and what the journal says of each. */
@Immutable
internal data class CompoundsRead(
    val compounds: List<PkCompoundSpec>, val overrides: Map<String, Double>,
    /** By compound, when its last dose was taken. */
    val lastTaken: Map<String, Long>,
    /** By compound, the names of its vials. */
    val vials: Map<String, List<String>>,
) {
    /** With the user's own half-life where there is one. */
    fun halfLife(spec: PkCompoundSpec): Double? = spec.halfLifeHours?.let { overrides[TodayLevels.canonical(spec.id)] ?: it }
}

/** A recipe as it is stored, and its doses as they stand now, in its order. */
@Immutable
internal data class Recipe(val stored: CoreBiohack.StackRecipeWire, val doses: List<CoreBiohack.RecipeDoseWire>)

@Immutable
internal data class RecipesRead(
    val recipes: List<Recipe>,
    val compounds: List<PkCompoundSpec>,
    val deleted: Set<String>,
    val programsRunning: Int = 0,
) {
    /** How many compounds a picker offers. One that the user deleted is still in [compounds], for the doses that name it. */
    val offered: Int get() = compounds.count { it.id !in deleted }

    fun spec(id: String): PkCompoundSpec? = JournalLevels.spec(id, compounds)

    /** The app's own library has names for more than the core does, so it is asked first. */
    fun isGone(dose: CoreBiohack.RecipeDoseWire): Boolean = spec(dose.compoundId).let { it == null || it.id in deleted }
}
