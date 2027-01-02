package com.noop.biohack

import com.noop.core.CorePk
import android.content.Context
import com.noop.NoopApplication
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.UnitFamily
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.core.CoreBiohack
import com.noop.core.CoreCompoundPlaces
import com.noop.core.CoreRuntime
import com.noop.core.CoreRuntime.BiohackAdmission
import com.noop.core.CoreGooseWire
import com.noop.core.StaleSnapshotTokenException
import com.noop.data.JournalFenceTokenDto
import com.noop.domain.GooseSessionClocks
import com.noop.domain.LogicalDay
import com.noop.stability.DbMaintenanceResult
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject

/**
 * Production Swift-backed `CoreBiohack v6` implementation of all 78 [BiohackStore] methods
 * (`v03-core-unification-spec.md` §2.5, `handover-int-1.md` §2).
 *
 * Every read routes through `CoreBiohackAdmission.OpenMode.ORDINARY_READ` (proven `SQLITE_OPEN_READONLY` on Swift);
 * every mutation routes through `CoreBiohackAdmission.OpenMode.ORDINARY_WRITE` (or `SCOPED_RESTORE_EXCLUSIVE` when
 * authenticated by an active scoped restore token), and every call carries `(dbPath, openMode, operationId, expectedGeneration)`.
 *
 * Persistent `journalRevision` (`PRAGMA application_id`) returned by Swift updates [BiohackMutationSignal] and
 * [com.noop.ProcessWriterAdmission.recordJournalRevision] without ever bumping `storeGeneration`.
 */
class CoreBiohackStore(
    override val storeHandle: BiohackStoreHandle,
) : BiohackStore, BiohackHandleAware, Closeable {

    private val dbPath: String get() = storeHandle.dbPath
    private val zoneId: ZoneId get() = storeHandle.zoneId
    private val ownerContext: Context? get() = storeHandle.ownerContext
    private val bundled = CorePk.CatalogScope { CorePk.catalog(ownerContext) }
    private val lastJournalRevision = AtomicLong(0L)

    @Volatile
    private var closed: Boolean = false

    private val strictJson: Json get() = CoreBiohack.strictJson

    /** Most recent persistent `PRAGMA application_id` revision observed from Swift `CoreBiohack`. */
    fun currentJournalRevision(): Long = lastJournalRevision.get()

    private fun checkOpen() {
        if (closed) throw JournalLetGoException("CoreBiohackStore is closed ($dbPath).")
    }

    private fun activeGeneration(): Long =
        ownerContext?.let { NoopApplication.writerAdmissionOrNull(it)?.currentGeneration() }
            ?: storeHandle.generation

    private fun zoneRecord(epochSec: Long = GooseSessionClocks.current().nowSec()): CoreGooseWire.ZoneRecord =
        CoreGooseWire.ZoneRecord.of(zoneId, Instant.ofEpochSecond(epochSec))

    private fun recordRevision(rev: Long) {
        if (rev <= 0L) return
        lastJournalRevision.getAndUpdate { cur -> if (rev > cur) rev else cur }
        ownerContext?.let { NoopApplication.writerAdmissionOrNull(it)?.recordJournalRevision(rev) }
        if (storeHandle.isLive) CoreCompoundPlaces.load(storeHandle.generation, rev) { CoreBiohack.callBiohackSync(it, baseArgs().toString(), readTicket(it)) }
    }

    private fun readTicket(op: String): BiohackAdmission.Ticket {
        checkOpen()
        val activeScoped = ownerContext?.let { NoopApplication.writerAdmissionOrNull(it)?.currentScopedRestoreToken() }
        return if (activeScoped != null && op in BiohackAdmission.scopedRestoreOps) {
            BiohackAdmission.Ticket(
                dbPath = dbPath,
                openMode = BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE,
                operationId = activeScoped.operationId,
                expectedGeneration = activeScoped.expectedGeneration,
                scopedRestoreToken = activeScoped.token,
            )
        } else {
            BiohackAdmission.Ticket(
                dbPath = dbPath,
                openMode = BiohackAdmission.OpenMode.ORDINARY_READ,
                operationId = "$op:${UUID.randomUUID()}",
                expectedGeneration = activeGeneration(),
            )
        }
    }

    private fun writeTicket(op: String): BiohackAdmission.Ticket {
        checkOpen()
        storeHandle.requireLiveWritable(op)
        val activeScoped = ownerContext?.let { NoopApplication.writerAdmissionOrNull(it)?.currentScopedRestoreToken() }
        return if (activeScoped != null && op in BiohackAdmission.scopedRestoreOps) {
            BiohackAdmission.Ticket(
                dbPath = dbPath,
                openMode = BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE,
                operationId = activeScoped.operationId,
                expectedGeneration = activeScoped.expectedGeneration,
                scopedRestoreToken = activeScoped.token,
            )
        } else {
            BiohackAdmission.Ticket(
                dbPath = dbPath,
                openMode = BiohackAdmission.OpenMode.ORDINARY_WRITE,
                operationId = "$op:${UUID.randomUUID()}",
                expectedGeneration = activeGeneration(),
            )
        }
    }

    private fun <T> withScopedRestoreTicket(op: String, block: (BiohackAdmission.Ticket) -> T): T {
        checkOpen()
        val admission = ownerContext?.let { NoopApplication.writerAdmissionOrNull(it) }
        val activeScoped = admission?.currentScopedRestoreToken()
        if (activeScoped != null) {
            return block(
                BiohackAdmission.Ticket(
                    dbPath = dbPath,
                    openMode = BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE,
                    operationId = activeScoped.operationId,
                    expectedGeneration = activeScoped.expectedGeneration,
                    scopedRestoreToken = activeScoped.token,
                ),
            )
        }
        if (admission != null) {
            CoreBiohack.wireAdmission(admission)
            val minted = admission.beginScopedRestore("$op:${UUID.randomUUID()}")
            return try {
                block(
                    BiohackAdmission.Ticket(
                        dbPath = dbPath,
                        openMode = BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE,
                        operationId = minted.operationId,
                        expectedGeneration = minted.expectedGeneration,
                        scopedRestoreToken = minted.token,
                    ),
                )
            } finally {
                admission.endScopedRestore(minted)
            }
        }
        val token = UUID.randomUUID().toString()
        val opId = "$op:${UUID.randomUUID()}"
        val ticket = BiohackAdmission.Ticket(
            dbPath = dbPath,
            openMode = BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE,
            operationId = opId,
            expectedGeneration = activeGeneration(),
            scopedRestoreToken = token,
        )
        return synchronized(standaloneRestoreLock) {
            if (BiohackAdmission.scopedRestoreVerifier != null) {
                block(ticket)
            } else {
                BiohackAdmission.scopedRestoreVerifier = { tok, opName -> tok == token && opName == opId }
                try {
                    block(ticket)
                } finally {
                    BiohackAdmission.scopedRestoreVerifier = null
                }
            }
        }
    }

    private fun scopedRestoreOrWriteTicket(op: String): BiohackAdmission.Ticket {
        checkOpen()
        val activeScoped = ownerContext?.let { NoopApplication.writerAdmissionOrNull(it)?.currentScopedRestoreToken() }
        if (activeScoped != null) {
            return BiohackAdmission.Ticket(
                dbPath = dbPath,
                openMode = BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE,
                operationId = activeScoped.operationId,
                expectedGeneration = activeScoped.expectedGeneration,
                scopedRestoreToken = activeScoped.token,
            )
        }
        return writeTicket(op)
    }

    private fun baseArgs(nowEpochSec: Long = GooseSessionClocks.current().nowSec()): JSONObject =
        JSONObject()
            .put("dbPath", dbPath)
            .put("zone", CoreGooseWire.encode(zoneRecord(nowEpochSec)))
            .put("nowEpochSec", nowEpochSec)

    private fun callReadPayloads(op: String, args: JSONObject): List<String> {
        val raw = CoreBiohack.callBiohackSync(op, args.toString(), readTicket(op))
        val res = strictJson.decodeFromString(PayloadsResponse.serializer(), raw)
        recordRevision(res.journalRevision)
        return res.payloadsJson
    }

    private fun callReadSinglePayload(op: String, args: JSONObject): String? {
        val raw = CoreBiohack.callBiohackSync(op, args.toString(), readTicket(op))
        val res = strictJson.decodeFromString(SinglePayloadResponse.serializer(), raw)
        recordRevision(res.journalRevision)
        return res.payloadJson
    }

    private fun callReadBool(op: String, args: JSONObject): Boolean {
        val raw = CoreBiohack.callBiohackSync(op, args.toString(), readTicket(op))
        val res = strictJson.decodeFromString(BoolReadResponse.serializer(), raw)
        recordRevision(res.journalRevision)
        return res.value
    }

    private fun callWriteBool(op: String, args: JSONObject): Boolean {
        val raw = try {
            CoreBiohack.callBiohackSync(op, args.toString(), writeTicket(op))
        } catch (e: com.noop.core.CoreBiohackException) {
            if (e.message?.contains("This dose was removed.") == true) {
                throw SaidRefusal("This dose was removed.", e)
            }
            throw e
        }
        val res = strictJson.decodeFromString(BoolMutationResponse.serializer(), raw)
        recordRevision(res.journalRevision)
        if (res.changed) BiohackMutationSignal.noteCommitted()
        return res.changed
    }

    // ---- 1-2: Stack ----

    override fun listStack(): List<StackCompound> =
        callReadPayloads("biohack.catalogRead", baseArgs().put("op", "listStack"))
            .map(BiohackJsonCodec::decodeStack)

    override fun upsertStackCompound(item: StackCompound) {
        callWriteBool(
            "biohack.catalogWrite",
            baseArgs().put("op", "upsertStackCompound").put("payloadJson", BiohackJsonCodec.encodeStack(item)),
        )
    }

    override fun upsertStackCompounds(items: List<StackCompound>) {
        callWriteBool(
            "biohack.catalogWrite",
            baseArgs().put("op", "upsertStackCompounds").put("payloadsJson", JSONArray(items.map(BiohackJsonCodec::encodeStack))),
        )
    }

    // ---- 3-12: Doses & Undo ----

    private fun writeSpec(id: String): PkCompoundSpec? =
        ClinicalCatalog.findByIdOrAlias(id)
            ?: ClinicalCatalog.findByIdOrAlias(bundled.specs, id)
            ?: ClinicalCatalog.findByIdOrAlias(listCustomCompounds(), id)

    private fun checkDoseUnit(event: DoseEvent) {
        if (event.doseUnknown) return
        require(event.doseAmount.isFinite() && event.doseAmount > 0 && event.doseMg.isFinite()) { "Enter a positive amount." }
        val spec = writeSpec(event.compoundId) ?: return // Retired compounds remain editable by the core.
        if (event.doseUnit.family == spec.unitFamily) return
        // Ask the journal about this specific lot. A mass on the payload alone cannot prove the strength.
        require(event.doseUnit == DoseUnit.ML && spec.unitFamily == UnitFamily.MASS &&
            !event.lotId.isNullOrBlank() && event.heldMg != null &&
            com.noop.data.DoseUnitCode.ML in doseUnits(event.compoundId, event.lotId).units) {
            "Choose a unit for ${spec.name} or a vial with a known strength."
        }
    }

    override fun logDose(event: DoseEvent, takenFromVial: Boolean?) {
        checkDoseUnit(event)
        callWriteBool(
            "biohack.doseWrite",
            baseArgs().put("op", "logDose").put("payloadJson", BiohackJsonCodec.encodeDose(event)).putOpt("takenFromVial", takenFromVial),
        )
    }

    override fun originalDose(id: String): DoseEvent? =
        callReadSinglePayload("biohack.doseRead", baseArgs().put("op", "originalDose").put("id", id))
            ?.let(BiohackJsonCodec::decodeDose)

    override fun logDoseStack(recipe: StackRecipe, events: List<DoseEvent>): Boolean =
        callWriteBool(
            "biohack.doseWrite.stack",
            baseArgs()
                .put("recipeName", recipe.name)
                .put("recipeSignature", recipe.signature)
                .put("eventsJson", JSONArray(events.map(BiohackJsonCodec::encodeDose))),
        )

    internal fun encodeUpdateDosePayload(event: DoseEvent): String =
        JSONObject(BiohackJsonCodec.encodeDose(event))
            .put("note", event.note)
            .put("overrideHalfLifeHours", event.overrideHalfLifeHours ?: JSONObject.NULL)
            .put("injectionSite", event.injectionSite ?: JSONObject.NULL)
            .put("injectionSiteSource", event.injectionSiteSource ?: JSONObject.NULL)
            .put("lotId", event.lotId ?: JSONObject.NULL)
            .put("presetId", event.presetId ?: JSONObject.NULL)
            .toString()

    override fun updateDose(event: DoseEvent, takenFromVial: Boolean?) {
        checkDoseUnit(event)
        val args = baseArgs().put("op", "updateDose").put("payloadJson", encodeUpdateDosePayload(event)).putOpt("takenFromVial", takenFromVial)
        // A compound of the phone's library that the core does not know goes with the edit: without it the core takes any unit for it.
        if (ClinicalCatalog.findByIdOrAlias(event.compoundId) == null) {
            ClinicalCatalog.findByIdOrAlias(bundled.specs, event.compoundId)?.let {
                args.put("customCompounds", JSONArray().put(JSONObject(BiohackJsonCodec.encodeCustomCompound(it))))
            }
        }
        callWriteBool("biohack.doseWrite", args)
    }

    override fun deleteDose(id: String): Boolean =
        callWriteBool("biohack.doseWrite", baseArgs().put("op", "deleteDose").put("id", id))

    override fun deleteDoseForUndo(id: String, operationId: String, journalOnly: Boolean): Boolean =
        callWriteBool(
            "biohack.doseUndo",
            baseArgs().put("id", id).put("operationId", operationId).put("journalOnly", journalOnly),
        )

    override fun deleteDosesAtomicallyByIds(doseIds: List<String>): Boolean {
        val unique = doseIds.distinct()
        if (unique.isEmpty()) return true
        val args = baseArgs()
            .put("ids", JSONArray(unique))
            .put("operationId", "batch-del:${UUID.randomUUID()}")
            .put("journalOnly", false)
        val raw = CoreBiohack.callBiohackSync("biohack.deleteDosesByIds", args.toString(), writeTicket("biohack.deleteDosesByIds"))
        val res = strictJson.decodeFromString(BatchDeleteReceiptDto.serializer(), raw)
        if (res.deletedCount > 0) BiohackMutationSignal.noteCommitted()
        return res.deletedCount == unique.size
    }

    override fun restoreDeletedDose(id: String, operationId: String): Boolean =
        callWriteBool(
            "biohack.doseUndo.restore",
            baseArgs().put("id", id).put("operationId", operationId),
        )

    override fun capturedStock(id: String): Pair<PkInventoryItem, Double>? {
        val raw = CoreBiohack.callBiohackSync(
            "biohack.doseRead",
            baseArgs().put("op", "capturedStock").put("id", id).toString(),
            readTicket("biohack.doseRead"),
        )
        val res = strictJson.decodeFromString(CapturedStockResponse.serializer(), raw)
        recordRevision(res.journalRevision)
        val json = res.inventoryPayloadJson ?: return null
        val applied = res.applied ?: return null
        return BiohackJsonCodec.decodeInventory(json) to applied
    }

    override fun doseRetired(id: String): Boolean =
        callReadBool("biohack.doseRead", baseArgs().put("op", "doseRetired").put("id", id))

    // ---- Undo of any tap, and the copies kept before an upgrade ----

    private fun undoArgs(nowMs: Long): JSONObject =
        JSONObject()
            .put("dbPath", dbPath)
            .put("zone", CoreGooseWire.encode(zoneRecord(Math.floorDiv(nowMs, 1_000L))))
            .put("nowEpochMs", nowMs)

    override fun undoable(nowMs: Long): List<UndoableOperation> {
        val ctx = ownerContext
        if (ctx != null && com.noop.core.CoreShadowHost.available && !com.noop.core.CoreShadowHost.running) {
            runCatching { com.noop.core.CoreShadowHost.openStore(ctx) }
        }
        val raw = CoreBiohack.callBiohackSync("biohack.undoList", undoArgs(nowMs).toString(), readTicket("biohack.undoList"))
        val res = strictJson.decodeFromString(UndoListResponse.serializer(), raw)
        recordRevision(res.journalRevision)
        return res.operations.map { UndoableOperation(it.id, it.kind, it.name, it.counts, it.madeAtMs, it.endsAtMs, it.day) }
    }

    override fun undo(operationId: String, nowMs: Long): UndoAnswer {
        if (com.noop.core.CoreUndo.isOfTheStrap(operationId)) {
            return com.noop.core.CoreUndo.undoNow(operationId, nowMs).also {
                if (it == UndoAnswer.Done) BiohackMutationSignal.noteCommitted()
            }
        }
        val args = undoArgs(nowMs).put("operationId", operationId)
        val raw = CoreBiohack.callBiohackSync("biohack.undo", args.toString(), writeTicket("biohack.undo"))
        val res = strictJson.decodeFromString(UndoResponse.serializer(), raw)
        recordRevision(res.journalRevision)
        return when (res.answer) {
            "done" -> UndoAnswer.Done.also { BiohackMutationSignal.noteCommitted() }
            "tooLate" -> UndoAnswer.TooLate
            "notFound" -> UndoAnswer.NotFound
            "changedSince" -> UndoAnswer.ChangedSince(res.kind.orEmpty(), res.name.orEmpty(), checkNotNull(res.atMs) { "biohack.undo: no atMs" })
            else -> error("biohack.undo: unknown answer ${res.answer}")
        }
    }

    // ---- 13-15: Recoveries ----

    override fun saveRecovery(id: String, payload: String) {
        callWriteBool("biohack.recoveryWrite", baseArgs().put("op", "saveRecovery").put("id", id).put("payload", payload))
    }

    override fun deleteRecovery(id: String) {
        callWriteBool("biohack.recoveryWrite", baseArgs().put("op", "deleteRecovery").put("id", id))
    }

    override fun recoveries(): Map<String, String> {
        val raw = CoreBiohack.callBiohackSync("biohack.recoveryRead", baseArgs().toString(), readTicket("biohack.recoveryRead"))
        val res = strictJson.decodeFromString(RecoveriesResponse.serializer(), raw)
        recordRevision(res.journalRevision)
        return res.entries
    }

    // ---- 16-17: Single Dose Lookup ----

    override fun getDoseById(id: String): DoseEvent? =
        callReadSinglePayload("biohack.doseRead", baseArgs().put("op", "getDoseById").put("id", id))
            ?.let(BiohackJsonCodec::decodeDose)

    override fun findDoseByExternalRef(externalRefId: String): DoseEvent? =
        callReadSinglePayload("biohack.doseRead", baseArgs().put("op", "findDoseByExternalRef").put("externalRefId", externalRefId))
            ?.let(BiohackJsonCodec::decodeDose)

    // ---- 18-22: Slot and meal marks ----

    override fun suppressExternalRef(externalRefId: String, reason: String, suppressedAtEpochSec: Long) {
        val raw = CoreBiohack.callBiohackSync(
            "biohack.foodDoseSync",
            baseArgs()
                .put("op", "suppressExternalRef")
                .put("externalRefId", externalRefId)
                .put("reason", reason)
                .put("suppressedAtEpochSec", suppressedAtEpochSec)
                .toString(),
            writeTicket("biohack.foodDoseSync"),
        )
        val res = strictJson.decodeFromString(FoodSyncWriteResponse.serializer(), raw)
        recordRevision(res.journalRevision)
        BiohackMutationSignal.noteCommitted()
    }

    override fun unsuppressExternalRef(externalRefId: String): Boolean {
        val raw = CoreBiohack.callBiohackSync(
            "biohack.foodDoseSync",
            baseArgs().put("op", "unsuppressExternalRef").put("externalRefId", externalRefId).toString(),
            writeTicket("biohack.foodDoseSync"),
        )
        val res = strictJson.decodeFromString(FoodSyncWriteResponse.serializer(), raw)
        recordRevision(res.journalRevision)
        if (res.count > 0) BiohackMutationSignal.noteCommitted()
        return res.count > 0
    }

    override fun isExternalRefSuppressed(externalRefId: String): Boolean =
        callReadBool("biohack.foodDoseSync.read", baseArgs().put("op", "isExternalRefSuppressed").put("externalRefId", externalRefId))

    override fun listFoodSuppressions(): List<PkFoodSuppression> =
        callReadPayloads("biohack.foodDoseSync.read", baseArgs().put("op", "listFoodSuppressions"))
            .map(BiohackJsonCodec::decodeFoodSuppression)

    // ---- 23-25: Scheduled Dose & Stack Confirmation (ms-authoritative receipts) ----

    override fun confirmScheduledDose(scheduleId: String, slotKey: String, doseEvent: DoseEvent): Boolean =
        confirmScheduledStackWithReceipts(listOf(ScheduledDoseConfirmation(scheduleId, slotKey, doseEvent))).isNotEmpty()

    override fun confirmScheduledStack(items: List<ScheduledDoseConfirmation>): Int =
        confirmScheduledStackWithReceipts(items).size

    override fun confirmScheduledStackWithReceipts(items: List<ScheduledDoseConfirmation>): List<ScheduledDoseCommitReceipt> {
        if (items.isEmpty()) return emptyList()
        val commitUtcMs = GooseSessionClocks.current().nowMs()
        val receipt = confirmScheduledStackWithAuthority(
            items = items,
            commitUtcMs = commitUtcMs,
            stackCaptureId = "stack:${UUID.randomUUID()}",
            requestId = "req:${UUID.randomUUID()}",
            expectedGeneration = activeGeneration(),
        )
        val insertedIds = receipt.insertedDoseIds
        if (insertedIds.size == items.size) {
            return items.zip(insertedIds) { item, mintedId ->
                ScheduledDoseCommitReceipt(item.scheduleId, item.slotKey, mintedId)
            }
        }
        val insertedSet = insertedIds.toSet()
        return items.filter { it.doseEvent.id in insertedSet }
            .map { ScheduledDoseCommitReceipt(it.scheduleId, it.slotKey, it.doseEvent.id) }
    }

    override fun widgetRevision(): Long {
        check(storeHandle.isLive)
        val op = CoreBiohack.JOURNAL_REVISION
        return JSONObject(CoreBiohack.callBiohackSync(op, baseArgs().toString(), readTicket(op))).getLong("journalRevision")
    }

    private fun JSONObject.bindWidget(key: WidgetTakeKey): JSONObject {
        check(storeHandle.isLive && activeGeneration() == storeHandle.generation)
        // Hosts without a process writer use the same unversioned source as the Glance model.
        val generation = ownerContext?.let { NoopApplication.writerAdmissionOrNull(it)?.currentGeneration() ?: 0L }
            ?: storeHandle.generation
        check(key.generation == generation)
        return put("expectedGeneration", generation).put("widget", JSONObject()
            .put("requestId", key.requestId).put("payloadHash", key.payloadHash).put("generation", generation)
            .put("revision", key.revision).put("committedAtMs", key.committedAtMs))
    }

    override fun lookupWidgetTake(key: WidgetTakeKey, nowMs: Long): WidgetTakeLookup {
        val op = CoreBiohack.OPEN_RECEIPTS
        val args = baseArgs(Math.floorDiv(nowMs, 1_000L)).put("nowMs", nowMs).bindWidget(key)
        val answer = JSONObject(CoreBiohack.callBiohackSync(op, args.toString(), readTicket(op)))
        return when (answer.getString("widgetStatus")) {
            "MISSING" -> WidgetTakeLookup.Missing
            "STALE" -> WidgetTakeLookup.Stale
            "MATCHED" -> {
                val saved = answer.getJSONObject("widgetReceipt")
                check(saved.getLong("committedAtMs") == key.committedAtMs)
                val dose = ScheduledDoseCommitReceipt(saved.getString("scheduleId"), saved.getString("slotKey"), saved.getString("doseId"))
                WidgetTakeLookup.Matched(DueTakeReceipt(saved.getString("stackCaptureId"), listOf(dose), key))
            }
            else -> error("Unknown widget receipt response")
        }
    }

    override fun takeWidget(item: ScheduledDoseConfirmation, key: WidgetTakeKey): DueTakeReceipt =
        takeDue(listOf(item), key.committedAtMs, key)

    override fun takeDue(items: List<ScheduledDoseConfirmation>, nowMs: Long): DueTakeReceipt =
        takeDue(items, nowMs, null)

    private fun takeDue(items: List<ScheduledDoseConfirmation>, nowMs: Long, widget: WidgetTakeKey?): DueTakeReceipt {
        if (items.isEmpty()) return DueTakeReceipt(null, emptyList())
        val requested = items.associateBy { it.slotKey }
        require(requested.size == items.size && nowMs >= 0L)
        val lots = JSONObject()
        items.forEach { item ->
            item.doseEvent.lotId?.let { lotId ->
                lots.put(item.scheduleId, CoreBiohack.LotDecisionWire.Confirmed(lotId, item.doseEvent.presetId, "acceptedSuggestion").toJson())
            }
        }
        val args = JSONObject()
            .put("dbPath", dbPath)
            .put("zone", CoreGooseWire.encode(zoneRecord(Math.floorDiv(nowMs, 1_000L))))
            .put("slotKeys", JSONArray(items.map { it.slotKey }))
            // What the cards showed. The core refuses a slot whose schedule now asks another dose.
            .put("shown", JSONArray(items.map {
                val dose = it.doseEvent
                JSONObject().put("slotKey", it.slotKey).put("compoundId", dose.compoundId).put("amount", dose.doseAmount)
                    .put("unit", dose.doseUnit.name).put("route", dose.route.name).put("formulation", dose.formulation.name)
                    .putOpt("dueAtEpochSec", it.dueAtEpochSec)
            }))
            .put("nowMs", nowMs)
            .put("lotDecisions", lots)
            // Only a dose whose card asks about its vial, and has no yes yet, is left out.
            .put("takenFromVial", JSONArray(items.filter { it.takenFromVial != false }.map { it.slotKey }))
        if (widget != null) args.bindWidget(widget)
        val raw = try {
            CoreBiohack.callBiohackSync(CoreBiohack.TAKE_DUE, args.toString(), writeTicket(CoreBiohack.TAKE_DUE))
        } catch (refused: com.noop.core.CoreBiohackException) {
            pagesReadAgain()
            throw refused
        }
        val take = try {
            decodeTakeDue(raw, requested, nowMs, widget)
        } catch (_: IllegalArgumentException) {
            // The write may have completed. Invalidate readers without retrying or exposing the raw reply.
            pagesReadAgain()
            throw com.noop.core.CoreBiohackException("biohack.takeDue: invalid Take receipt")
        }
        if (take.isEmpty) pagesReadAgain() else BiohackMutationSignal.noteCommitted()
        return take
    }

    /** Swift chooses new capture IDs and may skip some requested slots. Only returned items belong to this Undo. */
    private fun decodeTakeDue(
        raw: String, requested: Map<String, ScheduledDoseConfirmation>, nowMs: Long, widget: WidgetTakeKey?,
    ): DueTakeReceipt {
        val answer = strictJson.decodeFromString(CoreBiohack.TakeDueResponse.serializer(), raw)
        when (answer.status) {
            CoreBiohack.TakeDueStatus.ALREADY_LOGGED, CoreBiohack.TakeDueStatus.NOT_TAKEABLE -> {
                require(answer.receipt == null)
                return DueTakeReceipt(null, emptyList())
            }
            CoreBiohack.TakeDueStatus.COMMITTED -> Unit
        }

        val receipt = requireNotNull(answer.receipt)
        require(receipt.committedAtMs == nowMs && receipt.dayIso == LogicalDay.of(Instant.ofEpochMilli(nowMs), zoneId).toString())
        require(receipt.groupId.isNotBlank() && receipt.stackCaptureId.substringBeforeLast(':') == "stackcap:${receipt.groupId}" &&
            receipt.stackCaptureId.substringAfterLast(':').isNotBlank())
        require(receipt.itemReceipts.size in 1..requested.size)
        if (widget != null) require(requested.size == 1 && nowMs == widget.committedAtMs && widget.requestId.isNotBlank())

        val doseIds = mutableSetOf<String>()
        val bySlot = mutableMapOf<String, ScheduledDoseCommitReceipt>()
        for (capture in receipt.itemReceipts) {
            val item = requireNotNull(requested[capture.slotKey])
            require(capture.scheduleId == item.scheduleId && capture.slotKey !in bySlot)
            require(capture.doseId.isNotBlank() && capture.doseId !in requested && capture.doseId != receipt.stackCaptureId &&
                doseIds.add(capture.doseId))
            require(capture.committedAtMs == nowMs && capture.widgetRequestId == widget?.requestId)
            val shown = item.doseEvent.compoundId
            require(capture.compoundId.isNotBlank() && (capture.compoundId.equals(shown, ignoreCase = true) ||
                capture.compoundId.equals(ClinicalCatalog.findByIdOrAlias(shown)?.id, ignoreCase = true)))
            bySlot[item.slotKey] = ScheduledDoseCommitReceipt(item.scheduleId, item.slotKey, capture.doseId)
        }
        return DueTakeReceipt(receipt.stackCaptureId, requested.keys.mapNotNull(bySlot::get), widget)
    }

    /** A refused or unverified Take invalidates the displayed cards. */
    private fun pagesReadAgain() {
        com.noop.core.CoreReaderState.noteDoseJournalChanged()
        BiohackMutationSignal.noteCommitted()
    }

    override fun undoTake(receipt: DueTakeReceipt, nowMs: Long): Boolean {
        val takeId = receipt.takeId ?: return super.undoTake(receipt, nowMs)
        val args = JSONObject()
            .put("dbPath", dbPath)
            .put("zone", CoreGooseWire.encode(zoneRecord(Math.floorDiv(nowMs, 1_000L))))
            .put("stackCaptureId", takeId)
            .put("nowMs", nowMs)
        receipt.widget?.let { args.bindWidget(it) }
        val raw = CoreBiohack.callBiohackSync(CoreBiohack.UNDO_STACK_BATCH, args.toString(), writeTicket(CoreBiohack.UNDO_STACK_BATCH))
        val outcome = strictJson.decodeFromString(CoreBiohack.UndoStackBatchResponse.serializer(), raw).toOutcome()
        outcome.whyNotUndone(zoneId)?.let { throw SaidRefusal(it) }
        val undone = outcome.status == StackUndoStatus.UNDONE
        if (undone) BiohackMutationSignal.noteCommitted()
        return undone
    }

    /** Full millisecond-authoritative confirmation returning Swift [StackConfirmReceiptWire]. */
    fun confirmScheduledStackWithAuthority(
        items: List<ScheduledDoseConfirmation>,
        commitUtcMs: Long,
        stackCaptureId: String? = null,
        requestId: String? = null,
        payloadHash: String? = null,
        expectedGeneration: Long? = activeGeneration(),
    ): StackConfirmReceiptWire {
        val itemsArr = JSONArray().apply {
            items.forEach { item ->
                val e = item.doseEvent
                put(
                    JSONObject()
                        .put("scheduleId", item.scheduleId)
                        .put("slotKey", item.slotKey)
                        .put("doseId", e.id)
                        .put("compoundId", e.compoundId)
                        .put("compoundName", e.compoundName)
                        .put("doseAmount", e.doseAmount)
                        .put("doseUnit", e.doseUnit.name)
                        .put("takenAtEpochSec", e.takenAtEpochSec)
                        .put("route", e.route.name)
                        .put("formulation", e.formulation.name)
                        .put("note", e.note)
                        .apply {
                            e.injectionSite?.takeIf { it.isNotBlank() }?.let { put("injectionSite", it) }
                            e.injectionSiteSource?.takeIf { it.isNotBlank() }?.let { put("injectionSiteSource", it) }
                            e.lotId?.takeIf { it.isNotBlank() }?.let { put("lotId", it) }
                            e.presetId?.takeIf { it.isNotBlank() }?.let { put("presetId", it) }
                            e.programId?.takeIf { it.isNotBlank() }?.let { put("programId", it) }
                            e.scheduleStepIndex?.let { put("scheduleStepIndex", it) }
                            item.takenFromVial?.let { put("takenFromVial", it) }
                        },
                )
            }
        }
        val args = JSONObject()
            .put("dbPath", dbPath)
            .put("zone", CoreGooseWire.encode(zoneRecord(Math.floorDiv(commitUtcMs, 1_000L))))
            .put("items", itemsArr)
            .put("commitUtcMs", commitUtcMs)
        stackCaptureId?.let { args.put("stackCaptureId", it) }
        requestId?.let { args.put("requestId", it) }
        payloadHash?.let { args.put("payloadHash", it) }
        expectedGeneration?.let { args.put("expectedGeneration", it) }
        val raw = CoreBiohack.callBiohackSync(
            "biohack.confirmScheduledStack",
            args.toString(),
            writeTicket("biohack.confirmScheduledStack"),
        )
        val dto = strictJson.decodeFromString(CoreBiohack.StackConfirmReceiptDto.serializer(), raw)
        if (dto.insertedDoseIds.isNotEmpty()) BiohackMutationSignal.noteCommitted()
        return dto.toWire()
    }

    override fun commitDoseStack(
        items: List<CoreBiohack.StackDraftWire>,
        requestId: String,
        tapMs: Long,
    ): CoreBiohack.CommitDoseStackResponse {
        val drafts = JSONArray()
        items.forEach { item ->
            val sent = JSONObject().put("draft", item.draft.toJson()).put("draftHash", item.draftHash)
            item.doseId?.let { sent.put("doseId", it) }
            item.journalQuantity?.let { sent.put("journalQuantity", JSONObject().put("amount", it.amount).put("unit", it.unit)) }
            item.group?.let { sent.put("group", JSONObject().put("name", it.name).put("signature", it.signature)) }
            item.presetId?.let { sent.put("presetId", it) }
            drafts.put(sent)
        }
        val args = JSONObject()
            .put("dbPath", dbPath)
            .put("zone", CoreGooseWire.encode(zoneRecord(Math.floorDiv(tapMs, 1_000L))))
            .put("items", drafts)
            .put("requestId", requestId)
            .put("tapEpochMs", tapMs)
        val raw = CoreBiohack.callBiohackSync(CoreBiohack.COMMIT_DOSE_STACK, args.toString(), writeTicket(CoreBiohack.COMMIT_DOSE_STACK))
        val answer = CoreBiohack.wire.decodeFromString(CoreBiohack.CommitDoseStackResponse.serializer(), raw)
        if (answer.doseIds.isNotEmpty() && answer.status != "REPLAYED" && answer.status != "UNDONE") BiohackMutationSignal.noteCommitted()
        return answer
    }

    override fun stackShortfalls(drafts: List<CoreBiohack.DoseDraftWire>, nowMs: Long): CoreBiohack.StackShortfallsResponse {
        val args = JSONObject()
            .put("dbPath", dbPath)
            .put("zone", CoreGooseWire.encode(zoneRecord(Math.floorDiv(nowMs, 1_000L))))
            .put("nowMs", nowMs)
            .put("drafts", JSONArray(drafts.map { it.toJson() }))
        val raw = CoreBiohack.callBiohackSync(CoreBiohack.STACK_SHORTFALLS, args.toString(), readTicket(CoreBiohack.STACK_SHORTFALLS))
        return CoreBiohack.wire.decodeFromString(CoreBiohack.StackShortfallsResponse.serializer(), raw)
    }

    override fun daySlots(fromDayIso: String, toDayIso: String, nowEpochSec: Long): CoreBiohack.DaySlotsResponse {
        val args = JSONObject()
            .put("dbPath", dbPath)
            .put("zone", CoreGooseWire.encode(zoneRecord(nowEpochSec)))
            .put("nowEpochSec", nowEpochSec)
            .put("fromDayIso", fromDayIso)
            .put("toDayIso", toDayIso)
        val raw = CoreBiohack.callBiohackSync(CoreBiohack.DAY_SLOTS, args.toString(), readTicket(CoreBiohack.DAY_SLOTS))
        return CoreBiohack.wire.decodeFromString(CoreBiohack.DaySlotsResponse.serializer(), raw)
    }

    override fun doseUnits(compoundId: String, lotId: String?): CoreBiohack.DoseUnitsResponse {
        val args = baseArgs().put("compoundId", compoundId)
        lotId?.let { args.put("lotId", it) }
        val raw = CoreBiohack.callBiohackSync(CoreBiohack.DOSE_UNITS, args.toString(), readTicket(CoreBiohack.DOSE_UNITS))
        return CoreBiohack.wire.decodeFromString(CoreBiohack.DoseUnitsResponse.serializer(), raw)
    }

    // ---- 26-29: Dose Notes ----

    override fun insertDoseNote(note: DoseSessionNote) {
        callWriteBool(
            "biohack.noteWrite",
            baseArgs().put("op", "insertDoseNote").put("payloadJson", BiohackJsonCodec.encodeDoseNote(note)),
        )
    }

    override fun getDoseNotes(doseId: String): List<DoseSessionNote> =
        callReadPayloads("biohack.noteRead", baseArgs().put("op", "getDoseNotes").put("doseId", doseId))
            .map(BiohackJsonCodec::decodeDoseNote)

    override fun listAllDoseNotes(): List<DoseSessionNote> =
        callReadPayloads("biohack.noteRead", baseArgs().put("op", "listAllDoseNotes"))
            .map(BiohackJsonCodec::decodeDoseNote)

    override fun deleteDoseNote(noteId: String): Boolean =
        callWriteBool("biohack.noteWrite", baseArgs().put("op", "deleteDoseNote").put("noteId", noteId))

    // ---- 30-34: Window, Paged All Doses, Export Payloads & Recent ----

    override fun dosesForWindow(startEpochSec: Long, endEpochSec: Long): List<DoseEvent> =
        callReadPayloads(
            "biohack.doseRead.window",
            baseArgs().put("startEpochSec", startEpochSec).put("endEpochSec", endEpochSec),
        ).map(BiohackJsonCodec::decodeDose)

    override fun listAllDoses(): List<DoseEvent> =
        doseExportPayloads().map(BiohackJsonCodec::decodeDose)

    override fun dosesWithExternalRefPrefix(prefix: String): List<DoseEvent> =
        callReadPayloads("biohack.doseRead", baseArgs().put("op", "dosesWithExternalRefPrefix").put("prefix", prefix))
            .map(BiohackJsonCodec::decodeDose)

    /** Consistently paged under `(storeGeneration, journalRevision)`, retrying from page 1 on `STALE_SNAPSHOT_TOKEN`. */
    override fun doseExportPayloads(): List<String> = doseExportPayloadsPaged(pageSize = 200, maxRetries = 2).first

    /** Returns `(payloads, fenceToken)` for consistent CSV export snapshots (`DoseCsvSnapshot.kt`). */
    fun doseExportPayloadsPaged(pageSize: Int = 200, maxRetries: Int = 2): Pair<List<String>, JournalFenceTokenDto> {
        val safeLimit = pageSize.coerceIn(1, 200)
        val gen = activeGeneration()
        repeat(maxRetries + 1) { attempt ->
            try {
                val out = mutableListOf<String>()
                var cursor = 0
                var token: JournalFenceTokenDto? = null
                while (true) {
                    val args = baseArgs()
                        .put("cursor", cursor)
                        .put("limit", safeLimit)
                        .put("storeGeneration", gen)
                    token?.let { t ->
                        args.put(
                            "expectedFenceToken",
                            JSONObject().put("storeGeneration", t.storeGeneration).put("journalRevision", t.journalRevision),
                        )
                    }
                    val raw = CoreBiohack.callBiohackSync(
                        "biohack.doseExportPayloads",
                        args.toString(),
                        readTicket("biohack.doseExportPayloads"),
                    )
                    val page = strictJson.decodeFromString(CoreBiohack.PagedExportPayloadsResponse.serializer(), raw)
                    recordRevision(page.fenceToken.journalRevision)
                    token = page.fenceToken
                    out += page.payloads
                    val next = page.nextCursor ?: return out to page.fenceToken
                    cursor = next
                }
            } catch (stale: StaleSnapshotTokenException) {
                if (attempt == maxRetries) throw stale
            }
        }
        error("unreachable")
    }

    override fun recentDoses(limit: Int): List<DoseEvent> {
        val safeLimit = limit.coerceAtLeast(0)
        if (safeLimit == 0) return emptyList()
        return callReadPayloads("biohack.doseRead", baseArgs().put("op", "recentDoses").put("limit", safeLimit))
            .map(BiohackJsonCodec::decodeDose)
    }

    // ---- 35-36, 42: Schedules ----

    override fun listSchedules(): List<DoseSchedule> =
        callReadPayloads("biohack.scheduleRead", baseArgs().put("activeOnly", false))
            .map(BiohackJsonCodec::decodeSchedule)

    override fun activeSchedules(): List<DoseSchedule> =
        callReadPayloads("biohack.scheduleRead", baseArgs().put("activeOnly", true))
            .map(BiohackJsonCodec::decodeSchedule)

    override fun upsertSchedule(schedule: DoseSchedule) {
        callWriteBool(
            "biohack.scheduleWrite",
            baseArgs().put("op", "upsertSchedule").put("payloadJson", BiohackJsonCodec.encodeSchedule(schedule)),
        )
    }

    override fun deleteSchedule(id: String): Boolean =
        callWriteBool("biohack.scheduleWrite", baseArgs().put("op", "deleteSchedule").put("id", id))

    // ---- 37-39: Programs ----

    override fun listPrograms(activeOnly: Boolean): List<PkProgram> =
        callReadPayloads("biohack.programRead", baseArgs().put("activeOnly", activeOnly))
            .map(BiohackProgramCodec::decodeProgram)

    override fun upsertProgram(program: PkProgram) {
        callWriteBool(
            "biohack.programWrite",
            baseArgs().put("op", "upsertProgram").put("programJson", BiohackProgramCodec.encodeProgram(program)),
        )
    }

    override fun endProgram(id: String, nowEpochSec: Long): Boolean =
        callWriteBool("biohack.programWrite", baseArgs(nowEpochSec).put("op", "endProgram").put("id", id))

    override fun saveProgramDraft(programId: String, schedules: List<DoseSchedule>, timezoneId: String) {
        val args = baseArgs()
            .put("op", "saveProgramDraft")
            .put("programId", programId)
            .put("timezoneId", timezoneId)
            .put("schedulesJson", JSONArray(schedules.map(BiohackJsonCodec::encodeSchedule)))
        val raw = CoreBiohack.callBiohackSync("biohack.programWrite", args.toString(), writeTicket("biohack.programWrite"))
        val res = strictJson.decodeFromString(ProgramDraftResponse.serializer(), raw)
        recordRevision(res.journalRevision)
        BiohackMutationSignal.noteCommitted()
    }

    // ---- 40-41: Custom Behaviours ----

    override fun listCustomBehaviours(activeOnly: Boolean): List<CustomBehaviourRecord> =
        callReadPayloads("biohack.behaviourRead", baseArgs().put("activeOnly", activeOnly))
            .map(BiohackProgramCodec::decodeBehaviour)

    override fun replaceCustomBehaviours(items: List<CustomBehaviourRecord>) {
        val arr = JSONArray().apply {
            items.forEach { b ->
                put(
                    JSONObject()
                        .put("id", b.id)
                        .put("title", b.title)
                        .put("prompt", b.prompt)
                        .put("answerKind", b.answerKind.name)
                        .apply { b.linkedConfounder?.let { put("linkedConfounder", it) } }
                        .put("active", b.active)
                        .put("createdAtEpochSec", b.createdAtEpochSec)
                        .put("updatedAtEpochSec", b.updatedAtEpochSec)
                        .apply {
                            if (!b.group.isNullOrBlank()) put("group", b.group)
                            if (!b.unit.isNullOrBlank()) put("unit", b.unit)
                            put("sortIndex", b.sortIndex)
                            if (b.aliases.isNotEmpty()) put("aliases", JSONArray(b.aliases))
                        },
                )
            }
        }
        val raw = CoreBiohack.callBiohackSync(
            "biohack.replaceCustomBehaviours",
            baseArgs().put("items", arr).toString(),
            writeTicket("biohack.replaceCustomBehaviours"),
        )
        strictJson.decodeFromString(ReplaceCustomBehavioursResponse.serializer(), raw)
        BiohackMutationSignal.noteCommitted()
    }

    // ---- 43-50: Custom Compounds & Overrides ----

    override fun listCustomCompounds(): List<PkCompoundSpec> =
        callReadPayloads("biohack.catalogRead", baseArgs().put("op", "listCustomCompounds"))
            .map(BiohackJsonCodec::decodeCustomCompound)

    override fun addCompound(form: CoreBiohack.NewCompoundArgs): CoreBiohack.AddCompoundResponse {
        val args = form.putInto(baseArgs())
        val raw = CoreBiohack.callBiohackSync(CoreBiohack.ADD_COMPOUND, args.toString(), writeTicket(CoreBiohack.ADD_COMPOUND))
        val answer = CoreBiohack.wire.decodeFromString(CoreBiohack.AddCompoundResponse.serializer(), raw)
        if (answer.status == "added") BiohackMutationSignal.noteCommitted()
        return answer
    }

    override fun upsertCustomCompound(spec: PkCompoundSpec) {
        callWriteBool(
            "biohack.catalogWrite",
            baseArgs().put("op", "upsertCustomCompound").put("payloadJson", BiohackJsonCodec.encodeCustomCompound(spec)),
        )
    }

    override fun deleteCustomCompound(id: String): Boolean =
        callWriteBool("biohack.catalogWrite", baseArgs().put("op", "deleteCustomCompound").put("id", id))

    override fun deletedCompoundIds(): Set<String> =
        callReadPayloads("biohack.catalogRead", baseArgs().put("op", "listCustomCompounds"))
            .map(::JSONObject).filter { it.optBoolean("deleted") }.map { it.getString("id") }.toSet()

    override fun listCompoundOverrides(): List<PkCompoundOverride> =
        callReadPayloads("biohack.catalogRead", baseArgs().put("op", "listCompoundOverrides"))
            .map(BiohackJsonCodec::decodeCompoundOverride)

    override fun getCompoundOverride(compoundId: String): PkCompoundOverride? =
        callReadSinglePayload("biohack.catalogRead", baseArgs().put("op", "getCompoundOverride").put("compoundId", compoundId))
            ?.let(BiohackJsonCodec::decodeCompoundOverride)

    override fun upsertCompoundOverride(override: PkCompoundOverride) {
        callWriteBool(
            "biohack.catalogWrite",
            baseArgs().put("op", "upsertCompoundOverride").put("payloadJson", BiohackJsonCodec.encodeCompoundOverride(override)),
        )
    }

    override fun restoreCompoundOverride(id: String, applied: PkCompoundOverride?, previous: PkCompoundOverride?) {
        val args = baseArgs().put("op", "restoreCompoundOverride").put("id", id)
        applied?.let { args.put("appliedPayloadJson", BiohackJsonCodec.encodeCompoundOverride(it)) }
        previous?.let { args.put("previousPayloadJson", BiohackJsonCodec.encodeCompoundOverride(it)) }
        callWriteBool("biohack.catalogWrite", args)
    }

    override fun deleteCompoundOverride(compoundId: String): Boolean =
        callWriteBool("biohack.catalogWrite", baseArgs().put("op", "deleteCompoundOverride").put("id", compoundId))

    // ---- 51-57: Presets & Inventory ----

    override fun listPresets(compoundId: String?): List<PkPreset> {
        val args = baseArgs().put("op", "listPresets")
        compoundId?.let { args.put("compoundId", it) }
        return callReadPayloads("biohack.supplyRead", args).map(BiohackJsonCodec::decodePreset)
    }

    override fun presetDose(presetId: String): com.noop.biohack.pk.DoseQuantity? {
        val args = baseArgs().put("op", "presetDose").put("id", presetId)
        val raw = CoreBiohack.callBiohackSync("biohack.supplyRead", args.toString(), readTicket("biohack.supplyRead"))
        val answer = CoreBiohack.wire.decodeFromString(CoreBiohack.PresetDoseResponse.serializer(), raw)
        recordRevision(answer.journalRevision)
        val amount = answer.amount ?: return null
        val unit = answer.unit ?: return null
        return com.noop.biohack.pk.DoseQuantity(amount, com.noop.biohack.pk.DoseUnit.valueOf(unit.name))
    }

    override fun upsertPreset(preset: PkPreset) {
        callWriteBool(
            "biohack.supplyWrite",
            baseArgs().put("op", "upsertPreset").put("payloadJson", BiohackJsonCodec.encodePreset(preset)),
        )
    }

    override fun deletePreset(id: String): Boolean =
        callWriteBool("biohack.supplyWrite", baseArgs().put("op", "deletePreset").put("id", id))

    override fun listInventory(): List<PkInventoryItem> =
        callReadPayloads("biohack.supplyRead", baseArgs().put("op", "listInventory"))
            .map(BiohackJsonCodec::decodeInventory)

    override fun getInventory(compoundId: String): PkInventoryItem? =
        callReadSinglePayload("biohack.supplyRead", baseArgs().put("op", "getInventory").put("compoundId", compoundId))
            ?.let(BiohackJsonCodec::decodeInventory)

    override fun upsertInventory(item: PkInventoryItem) {
        callWriteBool(
            "biohack.supplyWrite",
            baseArgs().put("op", "upsertInventory").put("payloadJson", BiohackJsonCodec.encodeInventoryWrite(item, writeSpec(item.compoundId))),
        )
    }

    override fun deleteInventory(compoundId: String): Boolean =
        callWriteBool("biohack.supplyWrite", baseArgs().put("op", "deleteInventory").put("compoundId", compoundId))

    // ---- 58-62: Trials & Evidence ----

    override fun listTrials(): List<TrialRecord> =
        callReadPayloads("biohack.trialRead", baseArgs().put("op", "listTrials"))
            .map(BiohackJsonCodec::decodeTrial)

    override fun activeTrial(): TrialRecord? =
        callReadSinglePayload("biohack.trialRead", baseArgs().put("op", "activeTrial"))
            ?.let(BiohackJsonCodec::decodeTrial)

    // Keep the revision that came with the rows, not the latest unrelated read on this handle.
    internal data class ActivationSnapshot(val trials: List<TrialRecord>, val revision: Long, val generation: Long)

    internal fun activationSnapshot(): ActivationSnapshot {
        val op = "biohack.trialRead"
        val ticket = readTicket(op)
        val raw = CoreBiohack.callBiohackSync(op, baseArgs().put("op", "listTrials").toString(), ticket)
        val snapshot = strictJson.decodeFromString(PayloadsResponse.serializer(), raw)
        return ActivationSnapshot(snapshot.payloadsJson.map(BiohackJsonCodec::decodeTrial),
            snapshot.journalRevision, ticket.expectedGeneration)
    }

    internal fun activateTrial(snapshot: ActivationSnapshot, trial: TrialRecord, replacing: String?, nowSec: Long) {
        val op = "biohack.trialWrite"
        val ticket = writeTicket(op)
        check(ticket.expectedGeneration == snapshot.generation) { "Trial store changed during activation" }
        val args = baseArgs(nowSec).put("op", "activateTrial")
            .put("expectedRevision", snapshot.revision)
            .put("expectedActiveTrialId", replacing)
            .put("payloadJson", BiohackJsonCodec.encodeTrial(trial))
        val raw = CoreBiohack.callBiohackSync(op, args.toString(), ticket)
        val receipt = strictJson.decodeFromString(BoolMutationResponse.serializer(), raw)
        check(receipt.ok && receipt.changed) { "Trial activation was not committed" }
        recordRevision(receipt.journalRevision)
        BiohackMutationSignal.noteCommitted()
    }

    override fun saveTrial(trial: TrialRecord) {
        callWriteBool(
            "biohack.trialWrite",
            baseArgs().put("op", "saveTrial").put("payloadJson", BiohackJsonCodec.encodeTrial(trial)),
        )
    }

    override fun listEvidence(): List<EvidenceEntry> =
        callReadPayloads("biohack.trialRead", baseArgs().put("op", "listEvidence"))
            .map(BiohackJsonCodec::decodeEvidence)

    override fun saveEvidence(entry: EvidenceEntry) {
        callWriteBool(
            "biohack.trialWrite",
            baseArgs().put("op", "saveEvidence").put("payloadJson", BiohackJsonCodec.encodeEvidence(entry)),
        )
    }

    // ---- 63-65: Metabolic Logs ----

    override fun metabolicLog(date: String): MetabolicDayLog? =
        callReadSinglePayload("biohack.metabolicRead", baseArgs().put("op", "metabolicLog").put("date", date))
            ?.let(BiohackJsonCodec::decodeMetabolic)

    override fun listMetabolicLogs(): List<MetabolicDayLog> =
        callReadPayloads("biohack.metabolicRead", baseArgs().put("op", "listMetabolicLogs"))
            .map(BiohackJsonCodec::decodeMetabolic)

    override fun saveMetabolicLog(log: MetabolicDayLog) {
        callWriteBool(
            "biohack.metabolicWrite",
            baseArgs().put("payloadJson", BiohackJsonCodec.encodeMetabolic(log)),
        )
    }

    // ---- 66-67: Sailing Sessions (vault compat only) ----

    override fun listSailingSessions(): List<StoredSailingSession> =
        callReadPayloads("biohack.archiveRead", baseArgs())
            .map(BiohackJsonCodec::decodeSailing)

    override fun saveSailingSession(session: StoredSailingSession) {
        callWriteBool(
            "biohack.archiveWrite",
            baseArgs().put("payloadJson", BiohackJsonCodec.encodeSailing(session)),
        )
    }

    // ---- 68-69: Biomarker Panels ----

    override fun listBiomarkerPanels(): List<BiomarkerPanel> =
        callReadPayloads("biohack.biomarkerRead", baseArgs())
            .map(BiohackJsonCodec::decodePanel)

    override fun saveBiomarkerPanel(panel: BiomarkerPanel) {
        callWriteBool(
            "biohack.biomarkerWrite",
            baseArgs().put("payloadJson", BiohackJsonCodec.encodePanel(panel)),
        )
    }

    // ---- 70-71: Standalone JSON Vault v1-v6 (routed through Swift BiohackVaultCodec!) ----

    override fun exportBackupJson(nowMs: Long): String {
        val args = JSONObject()
            .put("dbPath", dbPath)
            .put("zone", CoreGooseWire.encode(zoneRecord(Math.floorDiv(nowMs, 1_000L))))
            .put("nowMs", nowMs)
        val raw = CoreBiohack.callBiohackSync("biohack.vaultExport", args.toString(), readTicket("biohack.vaultExport"))
        return strictJson.decodeFromString(CoreBiohack.VaultExportResponse.serializer(), raw).json
    }

    override fun importBackupJson(json: String): BiohackRestoreSummary {
        storeHandle.requireLiveWritable("biohack.vaultImport")
        val args = baseArgs().put("vaultJson", json)
        val raw = try {
            withScopedRestoreTicket("biohack.vaultImport") { ticket ->
                CoreBiohack.callBiohackSync("biohack.vaultImport", args.toString(), ticket)
            }
        } catch (e: com.noop.core.CoreBiohackException) {
            val msg = e.message.orEmpty()
            if (msg.contains("Biohack vault", ignoreCase = true) ||
                msg.contains("checksum mismatch", ignoreCase = true)
            ) {
                throw BiohackBackupException(msg.substringAfter("biohack.vaultImport: ", msg), e)
            }
            throw e
        }
        val res = strictJson.decodeFromString(CoreBiohack.VaultImportResponse.serializer(), raw)
        BiohackMutationSignal.noteCommitted()
        return BiohackRestoreSummary(
            schemaVersion = res.schemaVersion,
            exportedAtMs = res.exportedAtMs,
            stackCount = res.stackCount,
            doseCount = res.doseCount,
            protocolCount = res.protocolCount,
            observationCount = res.observationCount,
            evidenceCount = res.evidenceCount,
            metabolicCount = res.metabolicCount,
            sailingCount = res.sailingCount,
            biomarkerPanelCount = res.biomarkerPanelCount,
            scheduleCount = res.scheduleCount,
            customCompoundCount = res.customCompoundCount,
            compoundOverrideCount = res.compoundOverrideCount,
            doseNoteCount = res.doseNoteCount,
            foodSuppressionCount = res.foodSuppressionCount,
            presetCount = res.presetCount,
            inventoryCount = res.inventoryCount,
        )
    }

    // ---- 72-73: Maintenance & Migration-Free Snapshot ----

    override fun runMaintenance(): DbMaintenanceResult {
        val raw = CoreBiohack.callBiohackSync("biohack.maintenance", baseArgs().toString(), scopedRestoreOrWriteTicket("biohack.maintenance"))
        val r = strictJson.decodeFromString(CoreBiohack.MaintenanceResponse.serializer(), raw)
        return DbMaintenanceResult(
            dbName = r.dbName,
            quickCheckOk = r.quickCheckOk,
            quickCheckMessage = r.quickCheckMessage,
            walCheckpointed = r.walCheckpointed,
            optimized = r.optimized,
            sizeBytes = r.sizeBytes,
        )
    }

    override fun snapshotTo(staged: File): Boolean {
        val args = JSONObject().put("dbPath", dbPath).put("destPath", staged.absolutePath)
        val raw = withScopedRestoreTicket("biohack.backupSnapshot") { ticket ->
            CoreBiohack.callBiohackSync("biohack.backupSnapshot", args.toString(), ticket)
        }
        val r = strictJson.decodeFromString(CoreBiohack.BackupSnapshotResponse.serializer(), raw)
        return r.created && r.integrityOk && r.walBusy == 0
    }

    // ---- 74-75: Twin State ----

    override fun readTwinStateJson(key: String): String? {
        val raw = CoreBiohack.callBiohackSync("biohack.twinRead", baseArgs().put("key", key).toString(), readTicket("biohack.twinRead"))
        return strictJson.decodeFromString(TwinReadResponse.serializer(), raw).payloadJson
    }

    override fun writeTwinStateJson(
        payloadJson: String,
        updatedEpochSec: Long,
        schemaVersion: Int,
        key: String,
    ) {
        val args = baseArgs(updatedEpochSec)
            .put("key", key)
            .put("payloadJson", payloadJson)
            .put("schemaVersion", schemaVersion)
            .put("updatedEpochSec", updatedEpochSec)
        val raw = CoreBiohack.callBiohackSync("biohack.twinWrite", args.toString(), writeTicket("biohack.twinWrite"))
        strictJson.decodeFromString(TwinWriteResponse.serializer(), raw)
    }

    // ---- 76: Read-Only Pending Recovery Probe ----

    override fun hasPendingRecovery(): Boolean {
        val raw = CoreBiohack.callBiohackSync(
            "biohack.hasPendingRecovery",
            JSONObject().put("dbPath", dbPath).toString(),
            readTicket("biohack.hasPendingRecovery"),
        )
        return strictJson.decodeFromString(CoreBiohack.HasPendingRecoveryResponse.serializer(), raw).hasPendingRecovery
    }

    // ---- 77: Explicit Scoped Clear ----

    override fun clearAll() {
        storeHandle.requireLiveWritable("biohack.clearStore")
        val args = baseArgs().put("storeScope", storeHandle.mode.name)
        val raw = CoreBiohack.callBiohackSync("biohack.clearStore", args.toString(), scopedRestoreOrWriteTicket("biohack.clearStore"))
        strictJson.decodeFromString(CoreBiohack.ClearStoreResponse.serializer(), raw)
        BiohackMutationSignal.noteCommitted()
    }

    // ---- 78: Lifecycle Close ----

    override fun close() {
        closed = true
    }

    // ---- Strict Response DTOs (mirroring CoreBiohackCrudOps.swift & CoreBiohackV3Ops.swift) ----

    @Serializable
    private data class PayloadsResponse(val journalRevision: Long, val payloadsJson: List<String>)

    @Serializable
    private data class SinglePayloadResponse(val journalRevision: Long, val payloadJson: String?)

    @Serializable
    private data class BoolReadResponse(val journalRevision: Long, val value: Boolean)

    @Serializable
    private data class BoolMutationResponse(
        val ok: Boolean,
        val changed: Boolean,
        val journalRevision: Long,
        /** An edit that raised a dose above what its vial counted. The edit is stored all the same. */
        val lotCountedShort: Double? = null,
        /** An edit of a dose whose compound nobody has described to the core, so its unit was taken at its word. */
        val unitNotChecked: Boolean? = null,
    )

    @Serializable
    private data class CapturedStockResponse(val journalRevision: Long, val inventoryPayloadJson: String?, val applied: Double?)

    @Serializable
    private data class UndoListResponse(val journalRevision: Long, val operations: List<Operation>) {
        @Serializable
        data class Operation(
            val id: String,
            val kind: String,
            val name: String,
            val counts: Map<String, Int>,
            val madeAtMs: Long,
            val endsAtMs: Long,
            val day: String? = null,
        )
    }

    @Serializable
    private data class UndoResponse(
        val journalRevision: Long,
        val answer: String,
        val kind: String?,
        val name: String?,
        val atMs: Long?,
    )

    @Serializable
    private data class RecoveriesResponse(val journalRevision: Long, val entries: Map<String, String>)

    @Serializable
    private data class FoodSyncWriteResponse(val status: String, val count: Int, val journalRevision: Long)

    @Serializable
    private data class ProgramDraftResponse(
        val journalRevision: Long,
        val programJson: String,
        val schedulesJson: List<String>,
        val untouched: List<String>,
    )

    @Serializable
    private data class BatchDeleteReceiptDto(
        val operationId: String,
        val deletedDoseIds: List<String>,
        val deletedCount: Int,
    )

    @Serializable
    private data class ReplaceCustomBehavioursResponse(val count: Int)

    @Serializable
    private data class TwinReadResponse(val key: String, val payloadJson: String?)

    @Serializable
    private data class TwinWriteResponse(val ok: Boolean, val key: String)

    private companion object {
        val standaloneRestoreLock = Any()
    }
}
