package com.noop.core

import com.noop.readmodel.*
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Host-owned journal scope. The host holds the process lease through commit and publication. */
interface SupplyHost {
    fun <T> withJournal(block: () -> T): T
    suspend fun admit(block: () -> SupplyReceipt): SupplyReceipt
    fun catalog(): SupplyCatalog
    fun library(lots: List<InventoryVial>): CompoundLibraryState
    fun calendar(request: CalendarRequest): CalendarDetails
    suspend fun recipes(): RecipesState
    suspend fun assess(draft: VialInput): VialReading
}

class SupplyRevision internal constructor(internal val value: Long)

class SupplyContext private constructor(
    internal val host: SupplyHost,
    internal val path: String,
    internal val generation: Long,
    internal val zone: WeekZone,
    val now: EpochSeconds,
    val today: LogicalDay,
    val revision: SupplyRevision,
) {
    companion object {
        suspend fun capture(
            host: SupplyHost, path: String, generation: Long, zone: WeekZone, now: EpochSeconds, today: LogicalDay,
        ): Result<SupplyContext, CoreStoreError> = supplyResult {
            require(path.isNotBlank() && generation >= 0)
            val clock = zone.copy(transitions = zone.transitions.toList())
            val journal = Journal(host, path, generation, clock, now)
            val revision = host.withJournal { journal.revision() }
            SupplyContext(host, path, generation, clock, now, today, revision)
        }
    }
}

data class CalendarRequest(
    val context: SupplyContext,
    val from: LocalDate,
    val to: LocalDate,
    val only: ProgramChoice? = null,
)

data class RecipeItemInput(
    val compoundId: String, val doseAmount: Double, val doseUnit: SupplyUnit, val route: String,
    val formulation: String, val presetId: String?, val timingOffsetMinutes: Int, val sitePolicy: String?,
)
data class SaveRecipeIntent(val context: SupplyContext, val id: String, val name: String, val items: List<RecipeItemInput>)
data class DeleteRecipeIntent(val context: SupplyContext, val id: String)
data class VialInput(
    val vialId: String? = null, val compoundId: String? = null, val name: String? = null,
    val amount: Double? = null, val unit: SupplyUnit? = null, val diluentMl: Double? = null,
    val leftByHand: Double? = null, val dose: Double? = null, val doseUnit: SupplyUnit? = null,
    val mixedDayIso: String? = null, val useWithinDays: Int? = null,
)
data class VialDraftInput(val context: SupplyContext, val draft: VialInput)
class VialReading(val assessment: VialAssessment, internal val encodedAnswer: String)

/** Bound to the original read without retaining the journal or exposing the wire answer to the form. */
class VialPreview internal constructor(
    request: VialDraftInput, reading: VialReading, val state: VialDraftState,
) {
    internal val draft = request.draft
    private val path = request.context.path
    private val generation = request.context.generation
    private val revision = request.context.revision.value
    private val answer = reading.encodedAnswer

    internal fun confirmation(current: SupplyContext): JSONObject {
        if (path != current.path || generation != current.generation || revision != current.revision.value) {
            throw StoreFailure(CoreStoreError.Stale)
        }
        return JSONObject().put("revision", revision).put("answer", JSONObject(answer))
    }
}

class SaveVialIntent(val context: SupplyContext, val preview: VialPreview, val commitTime: () -> EpochSeconds)
data class DeleteVialIntent(val context: SupplyContext, val id: String)

/** A no-change reply carries the existing revision and never grants an Undo. */
class SupplyReceipt internal constructor(val changed: Boolean, val id: String, val revision: SupplyRevision)

interface SupplyPort {
    suspend fun vials(request: SupplyContext): Result<VialListState, CoreStoreError>
    suspend fun calendar(request: CalendarRequest): Result<CalendarState, CoreStoreError>
    suspend fun compounds(request: SupplyContext): Result<CompoundLibraryState, CoreStoreError>
    suspend fun saveRecipe(request: SaveRecipeIntent): Result<SupplyReceipt, CoreStoreError>
    suspend fun deleteRecipe(request: DeleteRecipeIntent): Result<SupplyReceipt, CoreStoreError>
    suspend fun vialDraft(request: VialDraftInput): Result<VialPreview, CoreStoreError>
    suspend fun saveVial(request: SaveVialIntent): Result<SupplyReceipt, CoreStoreError>
    suspend fun deleteVial(request: DeleteVialIntent): Result<SupplyReceipt, CoreStoreError>
    suspend fun recipes(request: SupplyContext): Result<RecipesState, CoreStoreError>

    companion object {
        val Default: SupplyPort = NativeSupply
    }
}

/** Program detail uses the same captured journal and calendar shares as the dose calendar. */
suspend fun SupplyContext.programShares(from: LocalDate, only: ProgramChoice?): Result<ProgramShares, CoreStoreError> =
    read {
        val answer = adherence(CalendarRequest(this@programShares, from, today.value, only))
        ProgramShares(answer.share("scope28d", "adherence28dPct"), answer.share("scopeProgram", "programAdherencePct"))
    }

data class ProgramShares(val recent: DoseShare?, val whole: DoseShare?)

sealed interface ProgramChange {
    data class Active(val active: Boolean) : ProgramChange
    data object End : ProgramChange
    data object Delete : ProgramChange
    data object DeleteSchedule : ProgramChange
}

suspend fun SupplyContext.changeProgram(id: String, change: ProgramChange): Result<SupplyReceipt, CoreStoreError> =
    write(id, if (change == ProgramChange.DeleteSchedule) "biohack.scheduleWrite" else "biohack.programWrite") {
        put("id", id)
        when (change) {
            is ProgramChange.Active -> put("op", "setProgramActive").put("active", change.active)
            ProgramChange.End -> put("op", "endProgram")
            ProgramChange.Delete -> put("op", "deleteProgram")
            ProgramChange.DeleteSchedule -> put("op", "deleteSchedule")
        }
    }

suspend fun SupplyContext.verifySnapshot(): Result<Unit, CoreStoreError> = supplyResult {
    host.withJournal { Journal(host, path, generation, zone, now).checkRevision(revision) }
}

private suspend fun <T> supplyResult(block: suspend () -> T): Result<T, CoreStoreError> =
    withContext(Dispatchers.IO) {
        try {
            Result.Ok(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: StoreFailure) {
            Result.Err(failure.reason)
        } catch (_: JSONException) {
            Result.Err(CoreStoreError.Decode)
        } catch (_: IllegalArgumentException) {
            Result.Err(CoreStoreError.Invalid)
        } catch (_: IllegalStateException) {
            Result.Err(CoreStoreError.Refused)
        } catch (_: UnsatisfiedLinkError) {
            Result.Err(CoreStoreError.Unavailable)
        } catch (_: Exception) {
            Result.Err(CoreStoreError.Storage)
        }
    }

private object NativeSupply : SupplyPort {
    override suspend fun vials(request: SupplyContext) = request.read {
        val lots = inventory()
        val answer = request.host.withJournal { call("biohack.vialLots") { put("activeOnly", false) } }
        val statuses = answer.rows("lots")
        val rows = answer.rows("supplies").map { it.status() }
        val supplies = rows.associateBy { it.lotId }
        val open = answer.strings("openLotIds")
        val ids = lots.map { it.id }.toSet()
        if (ids.size != lots.size || ids.any { it.isBlank() } || statuses.size != lots.size ||
            statuses.map { it.getString("id") }.toSet() != ids || rows.size != lots.size || supplies.keys != ids ||
            open.any { it !in ids } || open.distinct().size != open.size
        ) throw StoreFailure(CoreStoreError.Decode)
        val recipes = request.host.withJournal { call("biohack.stackRecipes") { put("activeOnly", true) } }.getJSONArray("recipes")
        VialListState(
            lots, supplies,
            statuses.filter { it.getBoolean("isExpired") }.map { it.getString("id") }.toSet(),
            statuses.filter { it.getBoolean("isLow") || it.getBoolean("isEmpty") }.map { it.getString("id") }.toSet(),
            open, request.host.catalog(), recipes.length(), request.now.value,
        )
    }

    override suspend fun calendar(request: CalendarRequest) = request.context.read {
        require(!request.to.isBefore(request.from))
        val shown = adherence(request)
        val today = request.context.today.value
        val recent = if (request.from == today.minusDays(27) && request.to == today) shown
            else adherence(request.copy(from = today.minusDays(27), to = today))
        CalendarState(
            shown.rows("days").map {
                AdherenceDay(it.getString("dayIso"), it.getString("stateCode"), it.getInt("dueCount"),
                    it.getInt("takenCount"), it.getInt("lateCount"), it.getInt("skippedCount"), it.getInt("openCount"))
            },
            shown.share("scopeProgram", "programAdherencePct"),
            recent.share("scope7d", "adherence7dPct"), recent.share("scope28d", "adherence28dPct"),
            request.context.host.calendar(request), request.context.host.catalog(), request.only,
        )
    }

    override suspend fun compounds(request: SupplyContext) = request.read { request.host.library(inventory()) }

    override suspend fun recipes(request: SupplyContext) = request.read { request.host.recipes() }

    override suspend fun vialDraft(request: VialDraftInput) = request.context.read {
        val host = request.context.host
        val reading = host.assess(request.draft)
        val now = reading.assessment
        suspend fun stored(id: String) = host.assess(VialInput(vialId = id, dose = now.doseAmount, doseUnit = now.doseUnit)).assessment
        VialPreview(request, reading, VialDraftState(now, request.draft.vialId?.let { stored(it) }, now.compareVialId?.let { stored(it) }))
    }

    override suspend fun saveRecipe(request: SaveRecipeIntent): Result<SupplyReceipt, CoreStoreError> {
        val items = request.items.toList()
        return request.context.write(request.id, "biohack.saveStackRecipe") {
            require(request.name.isNotBlank() && items.isNotEmpty())
            put("id", request.id).put("name", request.name).put("items", JSONArray(items.map { item ->
                require(item.compoundId.isNotBlank() && item.doseAmount.isFinite() && item.doseAmount > 0.0)
                JSONObject().put("compoundId", item.compoundId).put("doseAmount", item.doseAmount)
                    .put("doseUnit", item.doseUnit.name).put("route", item.route).put("formulation", item.formulation)
                    .put("presetId", item.presetId).put("timingOffsetMinutes", item.timingOffsetMinutes)
                    .put("sitePolicy", item.sitePolicy)
            }))
        }
    }

    override suspend fun deleteRecipe(request: DeleteRecipeIntent) =
        request.context.write(request.id, "biohack.deleteStackRecipe") { put("id", request.id) }

    override suspend fun saveVial(request: SaveVialIntent) =
        request.context.write(request.preview.draft.vialId, "biohack.saveVial") {
            val d = request.preview.draft
            put("confirmation", request.preview.confirmation(request.context))
            // This runs under writer admission and the file gate, after the revision check.
            put("nowEpochSec", request.commitTime().value)
            put("draft", JSONObject().put("vialId", d.vialId).put("compoundId", d.compoundId).put("name", d.name)
                .put("amount", d.amount).put("unit", d.unit?.name).put("diluentMl", d.diluentMl)
                .put("leftByHand", d.leftByHand).put("dose", d.dose).put("doseUnit", d.doseUnit?.name)
                .put("mixedDayIso", d.mixedDayIso).put("useWithinDays", d.useWithinDays))
        }

    override suspend fun deleteVial(request: DeleteVialIntent) =
        request.context.write(request.id, "biohack.supplyWrite") { put("op", "deleteInventoryLot").put("id", request.id) }
}

/** Host reads can cross several existing typed adapters. Accept only one stable journal snapshot. */
private suspend fun <T> SupplyContext.read(block: suspend Journal.() -> T) = supplyResult {
    val journal = Journal(host, path, generation, zone, now)
    host.withJournal { journal.checkRevision(revision) }
    val state = journal.block()
    host.withJournal { journal.checkRevision(revision) }
    state
}

private suspend fun SupplyContext.write(id: String?, op: String, encode: JSONObject.() -> Unit) = supplyResult {
    require(id == null || id.isNotBlank())
    val journal = Journal(host, path, generation, zone, now)
    currentCoroutineContext().ensureActive()
    host.admit {
        host.withJournal {
            journal.checkRevision(revision)
            val reply = journal.call(op, writing = true, encode = encode)
            try {
                val savedId = if (op == "biohack.saveVial") reply.getString("lotId") else requireNotNull(id)
                if (savedId.isBlank() || id != null && id != savedId) throw StoreFailure(CoreStoreError.UnknownCommit)
                val after = journal.revision()
                val changed = if (op == "biohack.saveVial") after.value != revision.value else reply.get("changed") as Boolean
                if (changed != (after.value != revision.value)) throw StoreFailure(CoreStoreError.UnknownCommit)
                SupplyReceipt(changed, savedId, after)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw StoreFailure(CoreStoreError.UnknownCommit)
            }
        }
    }
}

private class Journal(
    private val host: SupplyHost,
    private val path: String,
    private val generation: Long,
    private val zone: WeekZone,
    private val now: EpochSeconds,
) {
    fun checkRevision(expected: SupplyRevision) {
        if (revision().value != expected.value) throw StoreFailure(CoreStoreError.Stale)
    }

    fun revision() = SupplyRevision(call("biohack.journalRevision").getLong("journalRevision"))

    fun inventory() = host.withJournal {
        call("biohack.supplyRead") { put("op", "listInventoryLots").put("activeOnly", false) }
            .strings("payloadsJson").map { raw ->
                val lot = JSONObject(raw)
                InventoryVial(
                    lot.getString("id"), lot.getString("compoundId"), lot.text("presetId"), lot.getString("label"),
                    lot.getDouble("initialAmount"), lot.getDouble("remainingAmount"), lot.getString("unitLabel"),
                    lot.number("diluentMl"), lot.long("reconstitutedAtEpochSec"), lot.optBoolean("isActiveDraw", true),
                    lot.long("closedAtEpochSec"), lot.text("lastDayIso"), lot.text("note"),
                )
            }
    }

    fun adherence(request: CalendarRequest) = host.withJournal {
        call("biohack.adherenceCalendar") {
            put("fromDayIso", request.from.toString()).put("toDayIso", request.to.toString())
            put("todayIso", request.context.today.value.toString())
            request.only?.let { put(if (it.isProgram) "programId" else "scheduleId", it.id) }
        }
    }

    fun call(op: String, writing: Boolean = false, encode: JSONObject.() -> Unit = {}): JSONObject {
        val clock = JSONObject().put("offsetSec", zone.offsetSec)
        if (zone.transitions.isNotEmpty()) clock.put("transitions", JSONArray(zone.transitions.map {
            JSONObject().put("epochSec", it.epochSec).put("offsetSec", it.offsetSec)
        }))
        val args = JSONObject().put("dbPath", path).put("nowEpochSec", now.value).put("zone", clock).apply(encode)
        val mode = if (writing) CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_WRITE
            else CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_READ
        val ticket = CoreRuntime.BiohackAdmission.Ticket(path, mode, UUID.randomUUID().toString(), generation)
        if (!CoreRuntime.available) throw StoreUnavailable()
        val payload = buildString {
            for (c in args.toString()) {
                if (c.code < 128) append(c) else append("\\u").append(c.code.toString(16).padStart(4, '0'))
            }
        }
        val raw = CoreRuntime.callAdmitted(op, payload, ticket) ?: throw StoreFailure(when {
            CoreRuntime.refusedByStoreLatch(op) -> CoreStoreError.Refused
            writing -> CoreStoreError.UnknownCommit
            else -> CoreStoreError.Unavailable
        })
        val reply = try {
            JSONObject(raw)
        } catch (_: JSONException) {
            throw StoreFailure(if (writing) CoreStoreError.UnknownCommit else CoreStoreError.Decode)
        }
        if (reply.has("error")) throw StoreFailure(CoreStoreError.fromWireCode(reply.optString("error")))
        return reply
    }
}

private fun JSONObject.rows(key: String) = getJSONArray(key).let { rows -> List(rows.length()) { rows.getJSONObject(it) } }
private fun JSONObject.strings(key: String) = getJSONArray(key).let { rows -> List(rows.length()) { rows.getString(it) } }
private fun JSONObject.text(key: String) = if (isNull(key)) null else getString(key)
private fun JSONObject.number(key: String) = if (isNull(key)) null else getDouble(key)
private fun JSONObject.long(key: String) = if (isNull(key)) null else getLong(key)
private fun JSONObject.share(key: String, percent: String) = optJSONObject(key)?.let {
    DoseShare(it.getInt("taken"), it.getInt("due"), number(percent))
}
private fun JSONObject.strength() = optJSONObject("strength")?.let {
    VialStrength(it.getDouble("perMl"), SupplyUnit.valueOf(it.getString("unit")))
}
private fun JSONObject.draw() = optJSONObject("draw")?.let {
    VialDraw(it.getDouble("units"), it.getDouble("milliliters"), it.number("concentrationMgPerMl"),
        it.strength(), it.getString("lotId"), it.getString("lotLabel"))
}
private fun JSONObject.status() = VialStatus(
    getString("lotId"), strength(), number("doseAmount"), text("doseUnit")?.let(SupplyUnit::valueOf), draw(),
    optJSONObject("dosesLeft")?.let { DosesLeft(it.getInt("count"), it.getString("limit"), it.text("useByIso")) },
    optJSONArray("programs")?.let { values ->
        List(values.length()) { i ->
            val row = values.getJSONObject(i)
            VialProgram(row.getString("scheduleId"), row.text("programId"), row.getDouble("doseAmount"),
                SupplyUnit.valueOf(row.getString("doseUnit")), row.draw())
        }
    },
)
