package com.noop.biohack

import android.content.Context
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.CoreBiohack
import com.noop.data.JournalFenceTokenDto
import java.io.File
import java.security.MessageDigest
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/**
 * Deterministic JVM test seam implementing the complete 78-method `biohack.*` `CoreCall` RPC wire
 * contract (`handover-int-1.md` §2) over per-`dbPath` [InMemoryBiohackStore] instances.
 *
 * Lets every migrated Android unit test exercise real [CoreBiohackStore] + [CoreBiohack] strict
 * `kotlinx.serialization` decoding + [CoreBiohackAdmission] + [BiohackStoreHandle] without loading
 * native `.so` JNI libraries.
 *
 * Also supplies the test-only canonical vault v1–v6 JSON codec wired into [InMemoryBiohackStore]
 * so production `BiohackJsonCodec.kt` carries zero duplicate vault encoder.
 */
object FakeCoreBiohackSeam {
    const val BACKUP_FORMAT_V1 = "goose-biohack-vault-v1"
    const val BACKUP_FORMAT_V2 = "goose-biohack-vault-v2"
    const val BACKUP_FORMAT_V3 = "goose-biohack-vault-v3"
    const val BACKUP_FORMAT_V4 = "goose-biohack-vault-v4"
    const val BACKUP_FORMAT_V5 = "goose-biohack-vault-v5"
    const val BACKUP_FORMAT = "goose-biohack-vault-v6"
    const val BACKUP_SCHEMA_VERSION_V1 = 1
    const val BACKUP_SCHEMA_VERSION_V2 = 2
    const val BACKUP_SCHEMA_VERSION_V3 = 3
    const val BACKUP_SCHEMA_VERSION = 6

    private class StoreEntry(val dbPath: String, @Volatile var store: InMemoryBiohackStore) {
        val journalRevision = AtomicLong(1L)
        val receipts = ConcurrentHashMap<String, ReceiptRecord>()
        @Volatile var lastSyncedSha: String? = null
        @Volatile var diskChecked: Boolean = false
        fun bump(): Long {
            val next = journalRevision.incrementAndGet()
            lastSyncedSha = syncLiveSqliteFile(dbPath, store)
            diskChecked = true
            return next
        }
        fun rev(): Long = journalRevision.get()
    }

    private data class ReceiptRecord(
        val stackCaptureId: String,
        val requestId: String?,
        val payloadHash: String?,
        val operationId: String,
        val expectedGeneration: Long?,
        val insertedDoseIds: List<String>,
        val commitUtcMs: Long,
        val undoDeadlineUtcMs: Long,
        var undone: Boolean = false,
    )

    private val stores = ConcurrentHashMap<String, StoreEntry>()

    /** The vials `biohack.dueGroups` says each schedule's dose could be drawn from. */
    @Volatile
    var usableVials: Map<String, List<CoreBiohack.DueDoseLotWire>> = emptyMap()

    /** What the last `biohack.takeDue` was sent. */
    @Volatile
    var lastTakeDue: JSONObject? = null

    /** The zone a call was made in, as its offset at [epochSec]. */
    private fun zoneOf(args: JSONObject, epochSec: Long): ZoneId {
        val wire = com.noop.core.CoreGooseWire.decodeZone(args.getJSONObject("zone"))
        val offset = wire.transitions?.lastOrNull { it.epochSec <= epochSec }?.offsetSec ?: wire.offsetSec
        return java.time.ZoneOffset.ofTotalSeconds(offset)
    }

    @Volatile
    private var previousSeam: ((String, String) -> String?)? = null

    @Volatile
    private var installed: Boolean = false

    /** Installs this seam as [CoreBiohack.callSeam] and registers test-only vault hooks. */
    @Synchronized
    fun install() {
        InMemoryBiohackStore.vaultExporter = { s, nowMs -> exportVaultJson(s, nowMs) }
        InMemoryBiohackStore.vaultImporter = { s, json -> importVaultJson(s, json) }
        if (!installed) {
            previousSeam = CoreBiohack.callSeam
            installed = true
        }
        CoreBiohack.callSeam = ::dispatch
    }

    /** Restores the previous [CoreBiohack.callSeam], clears leaked admission verifiers, and optionally clears in-memory DB state. */
    @Synchronized
    fun uninstall(clearStores: Boolean = true) {
        if (installed) {
            CoreBiohack.callSeam = previousSeam
            previousSeam = null
            installed = false
        }
        com.noop.core.CoreRuntime.BiohackAdmission.scopedRestoreVerifier = null
        com.noop.core.CoreRuntime.BiohackAdmission.startupBarrierOpen = null
        com.noop.core.CoreRuntime.BiohackAdmission.generationVerifier = null
        if (clearStores) stores.clear()
        usableVials = emptyMap()
        lastTakeDue = null
    }

    /** Resets all in-memory stores keyed by `dbPath`. */
    fun reset() {
        stores.clear()
    }

    /**
     * Opens a real [CoreBiohackStore] backed by [FakeCoreBiohackSeam] for [dbName], preserving state
     * across close/reopen calls with the same path (just like SQLite on disk).
     */
    fun openStore(
        context: Context,
        dbName: String = BiohackStoreProvider.DEFAULT_DB_NAME,
        mode: BiohackStoreMode = BiohackStoreMode.LIVE,
        zoneId: ZoneId = ZoneId.systemDefault(),
        generation: Long = 1L,
    ): CoreBiohackStore {
        install()
        val admission = com.noop.NoopApplication.writerAdmissionOrNull(context.applicationContext)
        if (admission != null) {
            CoreBiohack.wireAdmission(admission)
        } else {
            com.noop.core.CoreRuntime.BiohackAdmission.scopedRestoreVerifier = null
            com.noop.core.CoreRuntime.BiohackAdmission.startupBarrierOpen = null
            com.noop.core.CoreRuntime.BiohackAdmission.generationVerifier = null
        }
        val path = if (dbName.contains('/')) dbName else context.getDatabasePath(dbName).absolutePath
        val entry = entryFor(path)
        reconcileDiskFile(entry)
        return CoreBiohackStore(
            BiohackStoreHandle(
                mode = mode,
                dbPath = path,
                zoneId = zoneId,
                generation = generation,
                ownerContext = context.applicationContext,
            ),
        )
    }

    /** Backing [InMemoryBiohackStore] for tests that inspect raw state directly. */
    fun backingStore(context: Context, dbName: String = BiohackStoreProvider.DEFAULT_DB_NAME): InMemoryBiohackStore {
        val path = if (dbName.contains('/')) dbName else context.getDatabasePath(dbName).absolutePath
        return entryFor(path).store
    }

    private fun entryFor(dbPath: String): StoreEntry {
        val key = dbPath.ifBlank { ":default:" }
        return stores.computeIfAbsent(key) { StoreEntry(key, InMemoryBiohackStore(emitMutationSignal = false)) }
    }

    private fun JSONObject.strOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else getString(key)

    private fun JSONObject.longOrNull(key: String): Long? =
        if (!has(key) || isNull(key)) null else getLong(key)

    private fun JSONObject.intOrNull(key: String): Int? =
        if (!has(key) || isNull(key)) null else getInt(key)

    private fun JSONObject.dblOrNull(key: String): Double? =
        if (!has(key) || isNull(key)) null else getDouble(key)

    private fun JSONObject.putNullOr(key: String, value: Any?): JSONObject =
        put(key, value ?: JSONObject.NULL)

    private fun payloadsResp(rev: Long, payloads: List<String>): String =
        JSONObject().put("journalRevision", rev).put("payloadsJson", JSONArray(payloads)).toString()

    private fun singlePayloadResp(rev: Long, payload: String?): String =
        JSONObject().put("journalRevision", rev).putNullOr("payloadJson", payload).toString()

    private fun boolReadResp(rev: Long, value: Boolean): String =
        JSONObject().put("journalRevision", rev).put("value", value).toString()

    private fun boolMutResp(rev: Long, changed: Boolean): String =
        JSONObject().put("ok", true).put("changed", changed).put("journalRevision", rev).toString()

    internal fun dispatch(op: String, argsJson: String): String {
        return try {
            val a = JSONObject(argsJson)
            val entry = entryFor(a.optString("dbPath", ":default:"))
            reconcileDiskFile(entry)
            val store = entry.store
            when (op) {
                // The export tests check the archive, not the meals.
                "biohack.unfinishedMealWrite" -> JSONObject().put("unfinished", false).toString()

                "biohack.journalHasEntries" -> JSONObject().put("hasEntries", true).toString()

                "biohack.ensureSchema" -> JSONObject()
                    .put("foundVersion", BiohackStoreProvider.DB_VERSION)
                    .put("currentVersion", BiohackStoreProvider.DB_VERSION)
                    .put("unindexedDoses", 0)
                    .toString()

                "biohack.openReceipts" -> {
                    val nowMs = a.getLong("nowMs")
                    a.optJSONObject("widget")?.let { key ->
                        val matching = entry.receipts.values.filter { it.requestId == key.getString("requestId") }
                        val rec = matching.singleOrNull()
                        val id = rec?.insertedDoseIds?.singleOrNull()
                        val dose = id?.let(store::getDoseById)
                        val answer = JSONObject().put("receipts", JSONArray())
                        if (matching.isEmpty()) return answer.put("widgetStatus", "MISSING").toString()
                        if (rec == null || rec.undone || nowMs !in rec.commitUtcMs until rec.undoDeadlineUtcMs ||
                            rec.payloadHash != key.getString("payloadHash") || rec.operationId != "confirm:${rec.stackCaptureId}" ||
                            rec.expectedGeneration != key.getLong("generation") || rec.commitUtcMs != key.getLong("committedAtMs") ||
                            dose == null || dose != store.originalDose(dose.id) || store.getDoseNotes(dose.id).isNotEmpty()
                        ) return answer.put("widgetStatus", "STALE").toString()
                        return answer.put("widgetStatus", "MATCHED").put("widgetReceipt", JSONObject()
                            .put("stackCaptureId", rec.stackCaptureId).put("scheduleId", dose.scheduleId)
                            .put("slotKey", dose.externalRefId).put("doseId", dose.id).put("committedAtMs", rec.commitUtcMs)).toString()
                    }
                    val arr = JSONArray()
                    entry.receipts.values
                        .filter { !it.undone && nowMs >= it.commitUtcMs && nowMs < it.undoDeadlineUtcMs }
                        .sortedByDescending { it.commitUtcMs }
                        .forEach { rec ->
                            val firstDose = rec.insertedDoseIds.firstOrNull()?.let { store.getDoseById(it) }
                            val summary = if (firstDose == null) {
                                "Dose"
                            } else if (firstDose.doseUnknown) {
                                "${firstDose.compoundName} (amount not recorded)"
                            } else {
                                "${firstDose.doseAmount} ${firstDose.doseUnit.symbol} ${firstDose.compoundName}"
                            }
                            arr.put(
                                JSONObject()
                                    .put("stackCaptureId", rec.stackCaptureId)
                                    .put("doseIds", JSONArray(rec.insertedDoseIds))
                                    .put("takenAtEpochSec", firstDose?.takenAtEpochSec ?: Math.floorDiv(rec.commitUtcMs, 1_000L))
                                    .put("commitUtcMs", rec.commitUtcMs)
                                    .put("undoDeadlineUtcMs", rec.undoDeadlineUtcMs)
                                    .put("sentence", summary)
                                    .put("status", "COMMITTED"),
                            )
                        }
                    JSONObject().put("receipts", arr).toString()
                }

                "biohack.commitDose" -> {
                    val draft = a.getJSONObject("draft")
                    val draftHash = a.getString("draftHash")
                    val tapMs = a.getLong("tapEpochMs")
                    val reqId = draft.optString("requestId", UUID.randomUUID().toString()).ifBlank { UUID.randomUUID().toString() }
                    val existing = entry.receipts.values.firstOrNull { it.requestId == reqId }
                    if (existing != null) {
                        val status = if (existing.undone) "UNDONE" else "REPLAYED"
                        val firstDose = existing.insertedDoseIds.firstOrNull()?.let { store.getDoseById(it) }
                        val sentence = if (firstDose == null) draft.optString("compoundName")
                        else if (firstDose.doseUnknown) "${firstDose.compoundName} (amount not recorded)"
                        else "${firstDose.doseAmount} ${firstDose.doseUnit.symbol} ${firstDose.compoundName}"
                        return JSONObject()
                            .put("status", status)
                            .put("sentence", sentence)
                            .put("draftHash", existing.payloadHash ?: draftHash)
                            .put("doseId", existing.insertedDoseIds.firstOrNull().orEmpty())
                            .put(
                                "receipt",
                                JSONObject()
                                    .put("stackCaptureId", existing.stackCaptureId)
                                    .putNullOr("requestId", existing.requestId)
                                    .putNullOr("payloadHash", existing.payloadHash)
                                    .put("operationId", existing.operationId)
                                    .putNullOr("expectedGeneration", existing.expectedGeneration)
                                    .put("insertedDoseIds", JSONArray(existing.insertedDoseIds))
                                    .put("retakeDoseIds", JSONArray())
                                    .put("stockLotEffects", JSONArray())
                                    .put("commitUtcMs", existing.commitUtcMs)
                                    .put("undoDeadlineUtcMs", existing.undoDeadlineUtcMs)
                                    .put("status", status),
                            )
                            .toString()
                    }
                    val amountObj = draft.getJSONObject("amount")
                    val knownObj = amountObj.optJSONObject("known")
                    val doseAmount = knownObj?.optDouble("value", 0.0) ?: 0.0
                    val doseUnitRaw = knownObj?.optString("unit", "mg") ?: "mg"
                    val doseUnit = requireNotNull(com.noop.biohack.pk.DoseUnit.fromCode(doseUnitRaw))
                    val doseUnknown = knownObj == null
                    val whenObj = draft.getJSONObject("when")
                    val takenAt = whenObj.optJSONObject("at")?.optLong("epochSec") ?: Math.floorDiv(tapMs, 1_000L)
                    val siteConfirmed = draft.optJSONObject("site")?.optJSONObject("confirmed")
                    val lotConfirmed = draft.optJSONObject("lot")?.optJSONObject("confirmed")
                    val slotObj = draft.optJSONObject("slot")
                    val compoundId = draft.getString("compoundId")
                    val compoundName = draft.optString("compoundName", compoundId)
                    val route = com.noop.biohack.pk.Route.entries.firstOrNull {
                        it.name.equals(draft.optString("route", "ORAL"), ignoreCase = true)
                    } ?: com.noop.biohack.pk.Route.ORAL
                    val formulation = com.noop.biohack.pk.Formulation.entries.firstOrNull {
                        it.name.equals(draft.optString("formulation", "IMMEDIATE_RELEASE"), ignoreCase = true)
                    } ?: com.noop.biohack.pk.Formulation.IMMEDIATE_RELEASE
                    val doseId = "dose:$reqId"
                    val event = DoseEvent(
                        id = doseId,
                        compoundId = compoundId,
                        compoundName = compoundName,
                        doseMg = if (doseUnknown) 0.0 else doseAmount,
                        takenAtEpochSec = takenAt,
                        halfLifeHours = 0.0,
                        doseAmount = if (doseUnknown) 0.0 else doseAmount,
                        doseUnit = doseUnit,
                        route = route,
                        formulation = formulation,
                        scheduleId = slotObj?.strOrNull("scheduleId"),
                        doseUnknown = doseUnknown,
                        note = draft.optString("note", ""),
                        overrideHalfLifeHours = draft.dblOrNull("overrideHalfLifeHours"),
                        externalRefId = slotObj?.strOrNull("slotKey"),
                        injectionSite = siteConfirmed?.strOrNull("siteCode"),
                        injectionSiteSource = siteConfirmed?.strOrNull("source"),
                        lotId = lotConfirmed?.strOrNull("lotId"),
                        presetId = lotConfirmed?.strOrNull("presetId"),
                        programId = slotObj?.strOrNull("programId"),
                        scheduleStepIndex = slotObj?.intOrNull("scheduleStepIndex"),
                    )
                    store.logDose(event)
                    entry.bump()
                    val captureId = "commitcap:$reqId"
                    val rec = ReceiptRecord(
                        stackCaptureId = captureId,
                        requestId = reqId,
                        payloadHash = draftHash,
                        operationId = reqId,
                        expectedGeneration = null,
                        insertedDoseIds = listOf(doseId),
                        commitUtcMs = tapMs,
                        undoDeadlineUtcMs = tapMs + 900_000L,
                    )
                    entry.receipts[captureId] = rec
                    val sentence = if (doseUnknown) "Log $compoundName (amount not recorded)" else "Log $doseAmount ${doseUnit.symbol} $compoundName"
                    JSONObject()
                        .put("status", "COMMITTED")
                        .put("sentence", sentence)
                        .put("draftHash", draftHash)
                        .put("doseId", doseId)
                        .put(
                            "receipt",
                            JSONObject()
                                .put("stackCaptureId", rec.stackCaptureId)
                                .putNullOr("requestId", rec.requestId)
                                .putNullOr("payloadHash", rec.payloadHash)
                                .put("operationId", rec.operationId)
                                .putNullOr("expectedGeneration", rec.expectedGeneration)
                                .put("insertedDoseIds", JSONArray(rec.insertedDoseIds))
                                .put("retakeDoseIds", JSONArray())
                                .put("stockLotEffects", JSONArray())
                                .put("commitUtcMs", rec.commitUtcMs)
                                .put("undoDeadlineUtcMs", rec.undoDeadlineUtcMs)
                                .put("status", "COMMITTED"),
                        )
                        .toString()
                }

                "biohack.journalRevision" -> JSONObject().put("journalRevision", entry.rev()).toString()
                "biohack.hasPendingRecovery" -> JSONObject().put("hasPendingRecovery", store.hasPendingRecovery()).toString()

                "biohack.catalogRead" -> when (val sub = a.getString("op")) {
                    "listStack" -> payloadsResp(entry.rev(), store.listStack().map(BiohackJsonCodec::encodeStack))
                    "listCustomCompounds" -> payloadsResp(entry.rev(), store.listCustomCompounds().map(BiohackJsonCodec::encodeCustomCompound))
                    "listCompoundOverrides" -> payloadsResp(entry.rev(), store.listCompoundOverrides().map(BiohackJsonCodec::encodeCompoundOverride))
                    "getCompoundOverride" -> singlePayloadResp(entry.rev(), store.getCompoundOverride(a.getString("compoundId"))?.let(BiohackJsonCodec::encodeCompoundOverride))
                    else -> err("unknown catalogRead.op: $sub")
                }

                "biohack.catalogWrite" -> {
                    val changed = when (val sub = a.getString("op")) {
                        "upsertStackCompound" -> { store.upsertStackCompound(BiohackJsonCodec.decodeStack(a.getString("payloadJson"))); true }
                        "upsertStackCompounds" -> {
                            val rows = a.getJSONArray("payloadsJson")
                            store.upsertStackCompounds(List(rows.length()) { BiohackJsonCodec.decodeStack(rows.getString(it)) })
                            true
                        }
                        "upsertCustomCompound" -> { store.upsertCustomCompound(BiohackJsonCodec.decodeCustomCompound(a.getString("payloadJson"))); true }
                        "deleteCustomCompound" -> store.deleteCustomCompound(a.getString("id"))
                        "upsertCompoundOverride" -> { store.upsertCompoundOverride(BiohackJsonCodec.decodeCompoundOverride(a.getString("payloadJson"))); true }
                        "restoreCompoundOverride" -> {
                            val applied = a.strOrNull("appliedPayloadJson")?.let(BiohackJsonCodec::decodeCompoundOverride)
                            val prev = a.strOrNull("previousPayloadJson")?.let(BiohackJsonCodec::decodeCompoundOverride)
                            store.restoreCompoundOverride(a.getString("id"), applied, prev); true
                        }
                        "deleteCompoundOverride" -> store.deleteCompoundOverride(a.getString("id"))
                        else -> return err("unknown catalogWrite.op: $sub")
                    }
                    boolMutResp(if (changed) entry.bump() else entry.rev(), changed)
                }

                "biohack.doseRead" -> when (val sub = a.getString("op")) {
                    "originalDose" -> singlePayloadResp(entry.rev(), store.originalDose(a.getString("id"))?.let(BiohackJsonCodec::encodeDose))
                    "capturedStock" -> {
                        val hit = store.capturedStock(a.getString("id"))
                        JSONObject()
                            .put("journalRevision", entry.rev())
                            .putNullOr("inventoryPayloadJson", hit?.first?.let(BiohackJsonCodec::encodeInventory))
                            .putNullOr("applied", hit?.second)
                            .toString()
                    }
                    "doseRetired" -> boolReadResp(entry.rev(), store.doseRetired(a.getString("id")))
                    "getDoseById" -> singlePayloadResp(entry.rev(), store.getDoseById(a.getString("id"))?.let(BiohackJsonCodec::encodeDose))
                    "findDoseByExternalRef" -> singlePayloadResp(entry.rev(), store.findDoseByExternalRef(a.getString("externalRefId"))?.let(BiohackJsonCodec::encodeDose))
                    "dosesWithExternalRefPrefix" -> payloadsResp(entry.rev(), store.dosesWithExternalRefPrefix(a.getString("prefix")).map(BiohackJsonCodec::encodeDose))
                    "recentDoses" -> payloadsResp(entry.rev(), store.recentDoses(a.optInt("limit", 50)).map(BiohackJsonCodec::encodeDose))
                    else -> err("unknown doseRead.op: $sub")
                }

                "biohack.doseRead.window" -> payloadsResp(
                    entry.rev(),
                    store.dosesForWindow(a.getLong("startEpochSec"), a.getLong("endEpochSec")).map(BiohackJsonCodec::encodeDose),
                )

                "biohack.doseExportPayloads" -> {
                    val curRev = entry.rev()
                    val curGen = a.optLong("storeGeneration", 0L)
                    val cursor = a.optInt("cursor", 0).coerceAtLeast(0)
                    val limit = a.optInt("limit", 50).coerceIn(1, 200)
                    if (cursor > 0) {
                        val exp = a.optJSONObject("expectedFenceToken")
                        if (exp == null || exp.getLong("storeGeneration") != curGen || exp.getLong("journalRevision") != curRev) {
                            return err("STALE_SNAPSHOT_TOKEN: journal fence changed")
                        }
                    }
                    val all = store.doseExportPayloads()
                    val page = all.drop(cursor).take(limit)
                    val next = if (cursor + page.size < all.size) cursor + page.size else null
                    JSONObject()
                        .put("fenceToken", JSONObject().put("storeGeneration", curGen).put("journalRevision", curRev))
                        .put("totalCount", all.size)
                        .put("cursor", cursor)
                        .putNullOr("nextCursor", next)
                        .put("payloads", JSONArray(page))
                        .toString()
                }

                "biohack.doseWrite" -> {
                    val changed = when (val sub = a.getString("op")) {
                        "logDose" -> { store.logDose(BiohackJsonCodec.decodeDose(a.getString("payloadJson"))); true }
                        "updateDose" -> { store.updateDose(BiohackJsonCodec.decodeDose(a.getString("payloadJson"))); true }
                        "deleteDose" -> store.deleteDose(a.getString("id"))
                        else -> return err("unknown doseWrite.op: $sub")
                    }
                    boolMutResp(if (changed) entry.bump() else entry.rev(), changed)
                }

                "biohack.doseWrite.stack" -> {
                    val recipe = StackRecipe(a.getString("recipeName"), a.getString("recipeSignature"))
                    val arr = a.getJSONArray("eventsJson")
                    val events = List(arr.length()) { BiohackJsonCodec.decodeDose(arr.getString(it)) }
                    val inserted = store.logDoseStack(recipe, events)
                    boolMutResp(if (inserted) entry.bump() else entry.rev(), inserted)
                }

                "biohack.doseUndo" -> {
                    val removed = store.deleteDoseForUndo(a.getString("id"), a.getString("operationId"), a.optBoolean("journalOnly", false))
                    boolMutResp(if (removed) entry.bump() else entry.rev(), removed)
                }

                "biohack.doseUndo.restore" -> {
                    val restored = store.restoreDeletedDose(a.getString("id"), a.getString("operationId"))
                    boolMutResp(if (restored) entry.bump() else entry.rev(), restored)
                }

                "biohack.deleteDosesByIds" -> {
                    val arr = a.getJSONArray("ids")
                    val ids = List(arr.length()) { arr.getString(it) }
                    val ok = store.deleteDosesAtomicallyByIds(ids)
                    val deleted = if (ok) ids.distinct() else emptyList()
                    if (deleted.isNotEmpty()) entry.bump()
                    JSONObject()
                        .put("operationId", a.getString("operationId"))
                        .put("deletedDoseIds", JSONArray(deleted))
                        .put("deletedCount", deleted.size)
                        .toString()
                }

                "biohack.confirmScheduledStack" -> {
                    val itemsArr = a.getJSONArray("items")
                    val commitMs = a.getLong("commitUtcMs")
                    val captureId = a.strOrNull("stackCaptureId") ?: "stack:${UUID.randomUUID()}"
                    val requestId = a.strOrNull("requestId")
                    val payloadHash = a.strOrNull("payloadHash")
                    val expectedGen = a.longOrNull("expectedGeneration")
                    val confs = List(itemsArr.length()) { i ->
                        val o = itemsArr.getJSONObject(i)
                        val event = DoseEvent(
                            id = o.getString("doseId"),
                            compoundId = o.getString("compoundId"),
                            compoundName = o.optString("compoundName", o.getString("compoundId")),
                            doseMg = o.getDouble("doseAmount"),
                            takenAtEpochSec = o.getLong("takenAtEpochSec"),
                            halfLifeHours = 0.0,
                            doseAmount = o.getDouble("doseAmount"),
                            doseUnit = com.noop.biohack.pk.DoseUnit.valueOf(o.getString("doseUnit")),
                            route = com.noop.biohack.pk.Route.valueOf(o.optString("route", "ORAL")),
                            formulation = com.noop.biohack.pk.Formulation.valueOf(o.optString("formulation", "IMMEDIATE_RELEASE")),
                            scheduleId = o.getString("scheduleId"),
                            note = o.optString("note", ""),
                            sourceKind = com.noop.biohack.pk.DoseSourceKind.SCHEDULE,
                            externalRefId = o.getString("slotKey"),
                            injectionSite = o.strOrNull("injectionSite"),
                            injectionSiteSource = o.strOrNull("injectionSiteSource"),
                            lotId = o.strOrNull("lotId"),
                            presetId = o.strOrNull("presetId"),
                            programId = o.strOrNull("programId"),
                            scheduleStepIndex = o.intOrNull("scheduleStepIndex") ?: o.intOrNull("stepIndex"),
                        )
                        ScheduledDoseConfirmation(o.getString("scheduleId"), o.getString("slotKey"), event)
                    }
                    val inserted = store.confirmScheduledStackWithReceipts(confs).map { it.doseId }
                    if (inserted.isNotEmpty()) entry.bump()
                    val rec = ReceiptRecord(
                        stackCaptureId = captureId,
                        requestId = requestId,
                        payloadHash = payloadHash,
                        operationId = requestId ?: "op:$captureId",
                        expectedGeneration = expectedGen,
                        insertedDoseIds = inserted,
                        commitUtcMs = commitMs,
                        undoDeadlineUtcMs = commitMs + 900_000L,
                    )
                    entry.receipts[captureId] = rec
                    JSONObject()
                        .put("stackCaptureId", rec.stackCaptureId)
                        .putNullOr("requestId", rec.requestId)
                        .putNullOr("payloadHash", rec.payloadHash)
                        .put("operationId", rec.operationId)
                        .putNullOr("expectedGeneration", rec.expectedGeneration)
                        .put("insertedDoseIds", JSONArray(rec.insertedDoseIds))
                        .put("retakeDoseIds", JSONArray())
                        .put("stockLotEffects", JSONArray())
                        .put("commitUtcMs", rec.commitUtcMs)
                        .put("undoDeadlineUtcMs", rec.undoDeadlineUtcMs)
                        .put("status", "COMMITTED")
                        .toString()
                }

                "biohack.dueGroups" -> com.noop.core.CoreBiohack.wire.encodeToString(
                    CoreBiohack.DueGroupsResponse.serializer(),
                    com.noop.data.CannedDue.daily(store, zoneOf(a, a.getLong("nowEpochSec")), a.getLong("nowEpochSec"), usableVials),
                )

                // Stores what the store's schedules hold, as the core does, and never what the caller thinks they hold.
                "biohack.takeDue" -> {
                    lastTakeDue = a
                    val nowMs = a.getLong("nowMs")
                    val widget = a.optJSONObject("widget")
                    if (widget != null) {
                        check(widget.getLong("revision") == entry.rev())
                        check(widget.getLong("generation") == a.getLong("expectedGeneration"))
                        check(widget.getLong("committedAtMs") == nowMs)
                        check(entry.receipts.values.none { it.requestId == widget.getString("requestId") })
                    }
                    val nowSec = Math.floorDiv(nowMs, 1_000L)
                    val zone = zoneOf(a, nowSec)
                    val asked = a.getJSONArray("slotKeys").let { keys -> List(keys.length()) { keys.getString(it) } }
                    val lots = a.optJSONObject("lotDecisions") ?: JSONObject()
                    val day = com.noop.data.CannedDue.daily(store, zone, nowSec)
                    val items = day.dueGroups.flatMap { it.items }.filter { it.slotKey in asked }
                    if (items.isEmpty()) {
                        val logged = asked.any { store.findDoseByExternalRef(it) != null }
                        JSONObject().put("status", if (logged) "ALREADY_LOGGED" else "NOT_TAKEABLE").toString()
                    } else {
                        val group = day.dueGroups.firstOrNull { it.items.containsAll(items) }
                        val groupId = group?.id ?: "due:${day.dayIso}"
                        val title = items.singleOrNull()?.compoundName ?: group?.title ?: "${items.size} doses"
                        val captureId = "stackcap:$groupId:${UUID.randomUUID()}"
                        val inserted = store.confirmScheduledStackWithReceipts(
                            items.map { item ->
                                val vial = lots.optJSONObject(item.scheduleId)?.optJSONObject("confirmed")
                                val unit = com.noop.biohack.pk.DoseUnit.valueOf(item.unit.name)
                                ScheduledDoseConfirmation(
                                    item.scheduleId, item.slotKey,
                                    DoseEvent(
                                        id = UUID.randomUUID().toString(), compoundId = item.compoundId, compoundName = item.compoundName,
                                        doseMg = item.amount, takenAtEpochSec = nowSec, halfLifeHours = 0.0, doseAmount = item.amount, doseUnit = unit,
                                        route = com.noop.biohack.pk.Route.valueOf(item.route.name), scheduleId = item.scheduleId, note = item.stepLabel,
                                        sourceKind = com.noop.biohack.pk.DoseSourceKind.SCHEDULE, externalRefId = item.slotKey,
                                        lotId = vial?.strOrNull("lotId"), presetId = vial?.strOrNull("presetId"),
                                    ),
                                )
                            },
                        )
                        if (inserted.isEmpty()) return JSONObject().put("status", "ALREADY_LOGGED").toString()
                        entry.bump()
                        entry.receipts[captureId] = ReceiptRecord(
                            stackCaptureId = captureId, requestId = widget?.getString("requestId"), payloadHash = widget?.getString("payloadHash"),
                            operationId = "confirm:$captureId",
                            expectedGeneration = widget?.getLong("generation"), insertedDoseIds = inserted.map { it.doseId },
                            commitUtcMs = nowMs, undoDeadlineUtcMs = nowMs + 900_000L,
                        )
                        val captures = inserted.map { saved ->
                            val dose = checkNotNull(store.getDoseById(saved.doseId))
                            JSONObject().put("doseId", saved.doseId).put("slotKey", saved.slotKey).put("scheduleId", saved.scheduleId)
                                .put("compoundId", dose.compoundId).put("compoundName", dose.compoundName)
                                .put("creditedStock", 0.0).put("committedAtMs", nowMs)
                                .putOpt("widgetRequestId", widget?.getString("requestId"))
                        }
                        JSONObject().put("status", "COMMITTED").put("receipt", JSONObject()
                            .put("stackCaptureId", captureId).put("groupId", groupId).put("groupTitle", title)
                            .put("dayIso", day.dayIso).put("itemReceipts", JSONArray(captures)).put("committedAtMs", nowMs)).toString()
                    }
                }

                "biohack.undoStackBatch" -> {
                    val captureId = a.getString("stackCaptureId")
                    val nowMs = a.getLong("nowMs")
                    val expectedGen = a.longOrNull("expectedGeneration")
                    val rec = entry.receipts[captureId]
                    // The core's rule: what the user did to one of the doses since stands in the way.
                    val changed = rec?.insertedDoseIds.orEmpty().mapNotNull(store::getDoseById)
                        .firstOrNull { it != store.originalDose(it.id) || store.getDoseNotes(it.id).isNotEmpty() }
                    val (status, removedIds) = when {
                        rec == null -> StackUndoStatus.CORRUPT_OR_MISSING_RECEIPT to emptyList()
                        rec.undone -> StackUndoStatus.ALREADY_UNDONE to emptyList()
                        expectedGen != null && rec.expectedGeneration != null && expectedGen != rec.expectedGeneration ->
                            StackUndoStatus.STALE_GENERATION to emptyList()
                        nowMs < rec.commitUtcMs || nowMs >= rec.undoDeadlineUtcMs ->
                            StackUndoStatus.EXPIRED to emptyList()
                        changed != null -> StackUndoStatus.CHANGED_SINCE to emptyList()
                        else -> {
                            val ok = store.deleteDosesAtomicallyByIds(rec.insertedDoseIds)
                            if (ok) {
                                rec.undone = true
                                entry.bump()
                                StackUndoStatus.UNDONE to rec.insertedDoseIds
                            } else {
                                StackUndoStatus.OWNERSHIP_MISMATCH to emptyList()
                            }
                        }
                    }
                    JSONObject()
                        .put("status", status.name)
                        .put("removedCount", removedIds.size)
                        .put("removedDoseIds", JSONArray(removedIds))
                        .apply {
                            if (status == StackUndoStatus.CHANGED_SINCE && changed != null) {
                                put("kind", "dose.changed").put("name", "${changed.doseAmount} ${changed.compoundName}").put("atMs", nowMs)
                            }
                        }
                        .toString()
                }

                "biohack.recoveryRead" -> {
                    val mapObj = JSONObject()
                    store.recoveries().forEach { (k, v) -> mapObj.put(k, v) }
                    JSONObject().put("journalRevision", entry.rev()).put("entries", mapObj).toString()
                }

                "biohack.recoveryWrite" -> {
                    when (val sub = a.getString("op")) {
                        "saveRecovery" -> store.saveRecovery(a.getString("id"), a.getString("payload"))
                        "deleteRecovery" -> store.deleteRecovery(a.getString("id"))
                        else -> return err("unknown recoveryWrite.op: $sub")
                    }
                    boolMutResp(entry.bump(), true)
                }

                "biohack.foodDoseSync.read" -> when (val sub = a.getString("op")) {
                    "isExternalRefSuppressed" -> boolReadResp(entry.rev(), store.isExternalRefSuppressed(a.getString("externalRefId")))
                    "listFoodSuppressions" -> payloadsResp(entry.rev(), store.listFoodSuppressions().map(BiohackJsonCodec::encodeFoodSuppression))
                    else -> err("unknown foodDoseSync.read.op: $sub")
                }

                "biohack.foodDoseSync" -> when (val sub = a.getString("op")) {
                    "suppressExternalRef" -> {
                        store.suppressExternalRef(a.getString("externalRefId"), a.getString("reason"), a.optLong("suppressedAtEpochSec", 0L))
                        JSONObject().put("status", "SUPPRESSED").put("count", 1).put("journalRevision", entry.bump()).toString()
                    }
                    "unsuppressExternalRef" -> {
                        val removed = store.unsuppressExternalRef(a.getString("externalRefId"))
                        JSONObject().put("status", if (removed) "UNSUPPRESSED" else "NOT_FOUND").put("count", if (removed) 1 else 0)
                            .put("journalRevision", if (removed) entry.bump() else entry.rev()).toString()
                    }
                    else -> err("unknown foodDoseSync.op: $sub")
                }

                "biohack.noteRead" -> when (val sub = a.getString("op")) {
                    "getDoseNotes" -> payloadsResp(entry.rev(), store.getDoseNotes(a.getString("doseId")).map(BiohackJsonCodec::encodeDoseNote))
                    "listAllDoseNotes" -> payloadsResp(entry.rev(), store.listAllDoseNotes().map(BiohackJsonCodec::encodeDoseNote))
                    else -> err("unknown noteRead.op: $sub")
                }

                "biohack.noteWrite" -> {
                    val changed = when (val sub = a.getString("op")) {
                        "insertDoseNote" -> { store.insertDoseNote(BiohackJsonCodec.decodeDoseNote(a.getString("payloadJson"))); true }
                        "deleteDoseNote" -> store.deleteDoseNote(a.getString("noteId"))
                        else -> return err("unknown noteWrite.op: $sub")
                    }
                    boolMutResp(if (changed) entry.bump() else entry.rev(), changed)
                }

                "biohack.scheduleRead" -> {
                    val list = if (a.optBoolean("activeOnly", false)) store.activeSchedules() else store.listSchedules()
                    payloadsResp(entry.rev(), list.map(BiohackJsonCodec::encodeSchedule))
                }

                "biohack.scheduleWrite" -> {
                    val changed = when (val sub = a.getString("op")) {
                        "upsertSchedule" -> { store.upsertSchedule(BiohackJsonCodec.decodeSchedule(a.getString("payloadJson"))); true }
                        "deleteSchedule" -> store.deleteSchedule(a.getString("id"))
                        else -> return err("unknown scheduleWrite.op: $sub")
                    }
                    boolMutResp(if (changed) entry.bump() else entry.rev(), changed)
                }

                "biohack.programRead" -> payloadsResp(
                    entry.rev(),
                    store.listPrograms(a.optBoolean("activeOnly", false)).map(BiohackProgramCodec::encodeProgram),
                )

                "biohack.programWrite" -> when (val sub = a.getString("op")) {
                    "upsertProgram" -> {
                        store.upsertProgram(BiohackProgramCodec.decodeProgram(a.getString("programJson")))
                        boolMutResp(entry.bump(), true)
                    }
                    else -> err("unknown programWrite.op: $sub")
                }

                "biohack.behaviourRead" -> payloadsResp(
                    entry.rev(),
                    store.listCustomBehaviours(a.optBoolean("activeOnly", false)).map(BiohackProgramCodec::encodeBehaviour),
                )

                "biohack.replaceCustomBehaviours" -> {
                    val arr = a.getJSONArray("items")
                    val records = List(arr.length()) { BiohackProgramCodec.decodeBehaviour(arr.getJSONObject(it).toString()) }
                    store.replaceCustomBehaviours(records)
                    entry.bump()
                    JSONObject().put("count", records.size).toString()
                }

                "biohack.supplyRead" -> when (val sub = a.getString("op")) {
                    "listPresets" -> payloadsResp(entry.rev(), store.listPresets(a.strOrNull("compoundId")).map(BiohackJsonCodec::encodePreset))
                    "listInventory" -> payloadsResp(entry.rev(), store.listInventory().map(BiohackJsonCodec::encodeInventory))
                    "getInventory" -> singlePayloadResp(entry.rev(), store.getInventory(a.getString("compoundId"))?.let(BiohackJsonCodec::encodeInventory))
                    else -> err("unknown supplyRead.op: $sub")
                }

                "biohack.supplyWrite" -> {
                    val changed = when (val sub = a.getString("op")) {
                        "upsertPreset" -> { store.upsertPreset(BiohackJsonCodec.decodePreset(a.getString("payloadJson"))); true }
                        "deletePreset" -> store.deletePreset(a.getString("id"))
                        "upsertInventory" -> { store.upsertInventory(BiohackJsonCodec.decodeInventory(a.getString("payloadJson"))); true }
                        "deleteInventory" -> store.deleteInventory(a.optString("compoundId", a.optString("id")))
                        else -> return err("unknown supplyWrite.op: $sub")
                    }
                    boolMutResp(if (changed) entry.bump() else entry.rev(), changed)
                }

                "biohack.trialRead" -> when (val sub = a.getString("op")) {
                    "listTrials" -> payloadsResp(entry.rev(), store.listTrials().map(BiohackJsonCodec::encodeTrial))
                    "activeTrial" -> singlePayloadResp(entry.rev(), store.activeTrial()?.let(BiohackJsonCodec::encodeTrial))
                    "listEvidence" -> payloadsResp(entry.rev(), store.listEvidence().map(BiohackJsonCodec::encodeEvidence))
                    else -> err("unknown trialRead.op: $sub")
                }

                "biohack.trialWrite" -> {
                    when (val sub = a.getString("op")) {
                        "saveTrial" -> store.saveTrial(BiohackJsonCodec.decodeTrial(a.getString("payloadJson")))
                        "saveEvidence" -> store.saveEvidence(BiohackJsonCodec.decodeEvidence(a.getString("payloadJson")))
                        else -> return err("unknown trialWrite.op: $sub")
                    }
                    boolMutResp(entry.bump(), true)
                }

                "biohack.metabolicRead" -> when (val sub = a.getString("op")) {
                    "metabolicLog" -> singlePayloadResp(entry.rev(), store.metabolicLog(a.getString("date"))?.let(BiohackJsonCodec::encodeMetabolic))
                    "listMetabolicLogs" -> payloadsResp(entry.rev(), store.listMetabolicLogs().map(BiohackJsonCodec::encodeMetabolic))
                    else -> err("unknown metabolicRead.op: $sub")
                }

                "biohack.metabolicWrite" -> {
                    store.saveMetabolicLog(BiohackJsonCodec.decodeMetabolic(a.getString("payloadJson")))
                    boolMutResp(entry.bump(), true)
                }

                "biohack.archiveRead" -> payloadsResp(entry.rev(), store.listSailingSessions().map(BiohackJsonCodec::encodeSailing))

                "biohack.archiveWrite" -> {
                    store.saveSailingSession(BiohackJsonCodec.decodeSailing(a.getString("payloadJson")))
                    boolMutResp(entry.bump(), true)
                }

                "biohack.biomarkerRead" -> payloadsResp(entry.rev(), store.listBiomarkerPanels().map(BiohackJsonCodec::encodePanel))

                "biohack.biomarkerWrite" -> {
                    store.saveBiomarkerPanel(BiohackJsonCodec.decodePanel(a.getString("payloadJson")))
                    boolMutResp(entry.bump(), true)
                }

                "biohack.vaultExport" -> JSONObject()
                    .put("json", exportVaultJson(store, a.getLong("nowMs")))
                    .put("schemaVersion", 6)
                    .put("said", "")
                    .toString()

                "biohack.vaultImport" -> {
                    val jsonStr = a.getString("vaultJson")
                    val s = importVaultJson(store, jsonStr)
                    entry.bump()
                    JSONObject()
                        .put("schemaVersion", s.schemaVersion)
                        .put("exportedAtMs", s.exportedAtMs)
                        .put("totalRecords", s.totalRecords)
                        .put("stackCount", s.stackCount)
                        .put("doseCount", s.doseCount)
                        .put("protocolCount", s.protocolCount)
                        .put("observationCount", s.observationCount)
                        .put("evidenceCount", s.evidenceCount)
                        .put("metabolicCount", s.metabolicCount)
                        .put("sailingCount", s.sailingCount)
                        .put("biomarkerPanelCount", s.biomarkerPanelCount)
                        .put("scheduleCount", s.scheduleCount)
                        .put("customCompoundCount", s.customCompoundCount)
                        .put("compoundOverrideCount", s.compoundOverrideCount)
                        .put("doseNoteCount", s.doseNoteCount)
                        .put("foodSuppressionCount", s.foodSuppressionCount)
                        .put("presetCount", s.presetCount)
                        .put("inventoryCount", s.inventoryCount)
                        .put("stackRecipeCount", 0)
                        .put("programCount", store.listPrograms().size)
                        .put("inventoryLotCount", 0)
                        .put("customBehaviourCount", store.listCustomBehaviours().size)
                        .put("said", "")
                        .toString()
                }

                "biohack.maintenance" -> {
                    val m = store.runMaintenance()
                    JSONObject()
                        .put("dbName", m.dbName)
                        .put("quickCheckOk", m.quickCheckOk)
                        .put("quickCheckMessage", m.quickCheckMessage)
                        .put("walCheckpointed", m.walCheckpointed)
                        .put("optimized", m.optimized)
                        .put("sizeBytes", m.sizeBytes)
                        .toString()
                }

                "biohack.backupSnapshot" -> {
                    val srcPath = a.getString("dbPath")
                    val src = File(srcPath)
                    val dest = File(a.getString("destPath"))
                    dest.parentFile?.mkdirs()
                    if (!src.isFile || src.length() < 16L) {
                        syncLiveSqliteFile(srcPath, store)
                    }
                    if (src.isFile && src.length() >= 16L) {
                        src.copyTo(dest, overwrite = true)
                    } else {
                        syncLiveSqliteFile(dest.absolutePath, store)
                    }
                    val bytes = dest.readBytes()
                    val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    JSONObject()
                        .put("created", true)
                        .put("destPath", dest.absolutePath)
                        .put("sizeBytes", bytes.size.toLong())
                        .put("walBusy", 0)
                        .put("walLogFrames", 0)
                        .put("walCheckpointedFrames", 0)
                        .put("integrityOk", true)
                        .put("sha256Hex", sha)
                        .toString()
                }

                "biohack.twinRead" -> {
                    val key = a.strOrNull("key") ?: BiohackStore.TWIN_STATE_SINGLETON_KEY
                    JSONObject().put("key", key).putNullOr("payloadJson", store.readTwinStateJson(key)).toString()
                }

                "biohack.twinWrite" -> {
                    val key = a.strOrNull("key") ?: BiohackStore.TWIN_STATE_SINGLETON_KEY
                    store.writeTwinStateJson(
                        payloadJson = a.getString("payloadJson"),
                        updatedEpochSec = a.optLong("updatedEpochSec", a.getLong("nowEpochSec")),
                        schemaVersion = a.optInt("schemaVersion", 1),
                        key = key,
                    )
                    entry.bump()
                    JSONObject().put("ok", true).put("key", key).toString()
                }

                "biohack.clearStore" -> {
                    store.clearAll()
                    entry.bump()
                    JSONObject().put("ok", true).put("storeScope", a.getString("storeScope")).toString()
                }

                else -> err("unhandled op in FakeCoreBiohackSeam: $op")
            }
        } catch (t: Throwable) {
            err(t.message ?: t.javaClass.simpleName)
        }
    }

    private fun fileSha256(file: File): String? = runCatching {
        if (!file.isFile) return null
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
    }.getOrNull()

    /** Keeps the in-memory seam store synchronized if a test deletes or overwrites the SQLite file on disk. */
    private fun reconcileDiskFile(entry: StoreEntry) {
        val dbPath = entry.dbPath
        if (dbPath.isBlank() || dbPath.startsWith(":") || !dbPath.contains('/')) return
        val lastSha = entry.lastSyncedSha
        val file = File(dbPath)
        if (lastSha == null) {
            if (entry.diskChecked) return
            entry.diskChecked = true
            if (!file.isFile) {
                entry.lastSyncedSha = syncLiveSqliteFile(dbPath, entry.store)
                return
            }
            val currentSha = fileSha256(file) ?: return
            loadDiskIntoEntry(entry, file, currentSha)
            return
        }
        if (!file.exists()) {
            entry.store = InMemoryBiohackStore(emitMutationSignal = false)
            entry.receipts.clear()
            entry.lastSyncedSha = null
            entry.diskChecked = false
            return
        }
        val currentSha = fileSha256(file) ?: return
        if (currentSha == lastSha) return
        loadDiskIntoEntry(entry, file, currentSha)
    }

    private fun loadDiskIntoEntry(entry: StoreEntry, file: File, currentSha: String) {
        val reloaded = InMemoryBiohackStore(emitMutationSignal = false)
        val ok = runCatching {
            val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                file.absolutePath,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
            )
            try {
                fun readTable(sql: String, onRow: (android.database.Cursor) -> Unit) {
                    runCatching {
                        db.rawQuery(sql, null).use { c ->
                            while (c.moveToNext()) onRow(c)
                        }
                    }
                }
                readTable("SELECT payload FROM stack_items") { reloaded.upsertStackCompound(BiohackJsonCodec.decodeStack(it.getString(0))) }
                readTable("SELECT payload FROM dose_logs") { reloaded.logDose(BiohackJsonCodec.decodeDose(it.getString(0))) }
                readTable("SELECT payload FROM metabolic_logs") { reloaded.saveMetabolicLog(BiohackJsonCodec.decodeMetabolic(it.getString(0))) }
                readTable("SELECT payload FROM pk_dose_schedules") { reloaded.upsertSchedule(BiohackJsonCodec.decodeSchedule(it.getString(0))) }
                readTable("SELECT payload FROM pk_programs") { reloaded.upsertProgram(BiohackProgramCodec.decodeProgram(it.getString(0))) }
                readTable("SELECT payload FROM pk_custom_behaviours") {
                    reloaded.replaceCustomBehaviours(reloaded.listCustomBehaviours(false) + BiohackProgramCodec.decodeBehaviour(it.getString(0)))
                }
                readTable("SELECT id, payload FROM pk_intake_recovery") { reloaded.saveRecovery(it.getString(0), it.getString(1)) }
                readTable("SELECT state_key, schema_version, payload_json, updated_epoch_sec FROM goose_twin_state") {
                    reloaded.writeTwinStateJson(it.getString(2), it.getLong(3), it.getInt(1), it.getString(0))
                }
            } finally {
                db.close()
            }
            true
        }.getOrDefault(false)
        if (ok) {
            entry.store = reloaded
            entry.lastSyncedSha = currentSha
        }
    }

    private fun syncLiveSqliteFile(dbPath: String, store: InMemoryBiohackStore): String? {
        if (dbPath.isBlank() || dbPath.startsWith(":") || !dbPath.contains('/')) return null
        val file = File(dbPath)
        val parent = file.parentFile ?: return null
        if (!parent.exists()) parent.mkdirs()
        return runCatching {
            val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file.absolutePath, null)
            try {
                db.execSQL("CREATE TABLE IF NOT EXISTS stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS pk_dose_schedules (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, start_epoch_sec INTEGER NOT NULL, active INTEGER NOT NULL, route TEXT NOT NULL, formulation TEXT NOT NULL, note TEXT NOT NULL DEFAULT '', program_id TEXT, cycle_on_days INTEGER, cycle_off_days INTEGER, cycle_anchor_day_iso TEXT, end_epoch_sec INTEGER, payload TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS pk_programs (id TEXT PRIMARY KEY, title TEXT NOT NULL, kind TEXT NOT NULL, payload TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS pk_custom_behaviours (id TEXT PRIMARY KEY, title TEXT NOT NULL, payload TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS pk_stack_recipes (id TEXT PRIMARY KEY, name TEXT NOT NULL, payload TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS pk_inventory_lots (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, payload TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS goose_twin_state (state_key TEXT PRIMARY KEY NOT NULL, schema_version INTEGER NOT NULL DEFAULT 1, payload_json TEXT NOT NULL, updated_epoch_sec INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS pk_intake_recovery (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
                val snap = store.snapshotStateForTest()
                db.beginTransaction()
                try {
                    db.execSQL("DELETE FROM stack_items")
                    snap.stack.forEach { s ->
                        db.execSQL("INSERT OR REPLACE INTO stack_items (id, payload) VALUES (?, ?)", arrayOf<Any>(s.id, BiohackJsonCodec.encodeStack(s)))
                    }
                    db.execSQL("DELETE FROM dose_logs")
                    snap.doses.forEach { d ->
                        db.execSQL("INSERT OR REPLACE INTO dose_logs (id, takenAt, payload) VALUES (?, ?, ?)", arrayOf<Any>(d.id, d.takenAtEpochSec, BiohackJsonCodec.encodeDose(d)))
                    }
                    db.execSQL("DELETE FROM metabolic_logs")
                    snap.metabolic.forEach { m ->
                        db.execSQL("INSERT OR REPLACE INTO metabolic_logs (id, payload) VALUES (?, ?)", arrayOf<Any>(m.date, BiohackJsonCodec.encodeMetabolic(m)))
                    }
                    db.execSQL("DELETE FROM pk_dose_schedules")
                    snap.schedules.forEach { sc ->
                        db.execSQL(
                            "INSERT OR REPLACE INTO pk_dose_schedules (id, compound_id, start_epoch_sec, active, route, formulation, note, program_id, cycle_on_days, cycle_off_days, cycle_anchor_day_iso, end_epoch_sec, payload) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            arrayOf<Any?>(sc.id, sc.compoundId, sc.startEpochSec, if (sc.active) 1 else 0, sc.route.name, sc.formulation.name, sc.note, sc.programId, sc.cycleOnDays, sc.cycleOffDays, sc.cycleAnchorDayIso, sc.endEpochSec, BiohackJsonCodec.encodeSchedule(sc)),
                        )
                    }
                    db.execSQL("DELETE FROM pk_programs")
                    snap.programs.forEach { p ->
                        db.execSQL("INSERT OR REPLACE INTO pk_programs (id, title, kind, payload) VALUES (?, ?, ?, ?)", arrayOf<Any>(p.id, p.title, p.kind.name, BiohackProgramCodec.encodeProgram(p)))
                    }
                    db.execSQL("DELETE FROM pk_custom_behaviours")
                    snap.customBehaviours.forEach { b ->
                        db.execSQL("INSERT OR REPLACE INTO pk_custom_behaviours (id, title, payload) VALUES (?, ?, ?)", arrayOf<Any>(b.id, b.title, BiohackProgramCodec.encodeBehaviour(b)))
                    }
                    db.execSQL("DELETE FROM pk_intake_recovery")
                    snap.recoveries.forEach { (k, v) ->
                        db.execSQL("INSERT OR REPLACE INTO pk_intake_recovery (id, payload) VALUES (?, ?)", arrayOf<Any>(k, v))
                    }
                    db.execSQL("DELETE FROM goose_twin_state")
                    store.readTwinStateJson(BiohackStore.TWIN_STATE_SINGLETON_KEY)?.let { payload ->
                        db.execSQL(
                            "INSERT OR REPLACE INTO goose_twin_state (state_key, schema_version, payload_json, updated_epoch_sec) VALUES (?, ?, ?, ?)",
                            arrayOf<Any>(BiohackStore.TWIN_STATE_SINGLETON_KEY, 1, payload, 0L),
                        )
                    }
                    db.version = 6
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            } finally {
                db.close()
            }
            fileSha256(file)
        }.getOrNull()
    }

    private fun err(message: String): String = JSONObject().put("error", message).toString()

    // ---- Test-Only Canonical Vault JSON v1–v6 Codec ----

    fun exportVaultJson(store: InMemoryBiohackStore, nowMs: Long): String {
        val snap = store.snapshotStateForTest()
        val sortedStack = snap.stack.sortedBy { it.id }
        val sortedDoses = snap.doses.sortedWith(compareBy<DoseEvent> { it.takenAtEpochSec }.thenBy { it.id })
        val sortedProtocols = snap.trials.sortedBy { it.protocol.trialId }
        val sortedEvidence = snap.evidence.sortedBy { it.evidenceId }
        val sortedMetabolic = snap.metabolic.sortedBy { it.date }
        val sortedSailing = snap.sailing.sortedBy { it.report.sessionId }
        val sortedPanels = snap.panels.sortedWith(compareBy<BiomarkerPanel> { it.date }.thenBy { it.panelId })
        val sortedSchedules = snap.schedules.sortedBy { it.id }
        val sortedCustomCompounds = snap.customCompounds.sortedBy { it.id }
        val sortedOverrides = snap.compoundOverrides.sortedBy { it.compoundId }
        val sortedDoseNotes = snap.doseNotes.sortedWith(compareBy<DoseSessionNote> { it.recordedAtEpochSec }.thenBy { it.id })
        val sortedSuppressions = snap.foodSuppressions.sortedBy { it.externalRefId }
        val sortedPresets = snap.presets.sortedWith(compareBy<PkPreset> { it.compoundId }.thenBy { it.createdAtEpochSec }.thenBy { it.id })
        val sortedInventory = snap.inventory.sortedBy { it.compoundId }

        val observationsArr = JSONArray().apply {
            sortedProtocols.forEach { t ->
                fun appendPhase(phase: String, obsList: List<DailyTrialObservation>) {
                    obsList.sortedBy { it.date }.forEach { obs ->
                        put(
                            JSONObject().apply {
                                put("trialId", t.protocol.trialId)
                                put("phase", phase)
                                put("date", obs.date)
                                put("metricValue", obs.metricValue)
                                if (obs.doseTaken != null) put("doseTaken", obs.doseTaken)
                                put("confounders", JSONArray(obs.confounders.map { it.name }.sorted()))
                            },
                        )
                    }
                }
                appendPhase("BASELINE", t.baselineObservations)
                appendPhase("ACTIVE", t.activeObservations)
                appendPhase("WASHOUT", t.washoutObservations)
            }
        }

        val payload = JSONObject().apply {
            put("stack", JSONArray().apply { sortedStack.forEach { put(JSONObject(BiohackJsonCodec.encodeStack(it))) } })
            put("doses", JSONArray().apply { sortedDoses.forEach { put(JSONObject(snap.rawRows[it.id] ?: BiohackJsonCodec.encodeDose(it))) } })
            put("protocols", JSONArray().apply { sortedProtocols.forEach { put(JSONObject(BiohackJsonCodec.encodeTrial(it))) } })
            put("observations", observationsArr)
            put("evidenceLedger", JSONArray().apply { sortedEvidence.forEach { put(JSONObject(BiohackJsonCodec.encodeEvidence(it))) } })
            put("metabolicLogs", JSONArray().apply { sortedMetabolic.forEach { put(JSONObject(BiohackJsonCodec.encodeMetabolic(it))) } })
            put("sailingSessions", JSONArray().apply { sortedSailing.forEach { put(JSONObject(BiohackJsonCodec.encodeSailing(it))) } })
            put("biomarkerPanels", JSONArray().apply { sortedPanels.forEach { put(JSONObject(BiohackJsonCodec.encodePanel(it))) } })
            put("schedules", JSONArray().apply { sortedSchedules.forEach { put(JSONObject(BiohackJsonCodec.encodeSchedule(it))) } })
            put("customCompounds", JSONArray().apply { sortedCustomCompounds.forEach { put(JSONObject(BiohackJsonCodec.encodeCustomCompound(it))) } })
            put("compoundOverrides", JSONArray().apply { sortedOverrides.forEach { put(JSONObject(BiohackJsonCodec.encodeCompoundOverride(it))) } })
            put("doseNotes", JSONArray().apply { sortedDoseNotes.forEach { put(JSONObject(BiohackJsonCodec.encodeDoseNote(it))) } })
            put("foodSuppressions", JSONArray().apply { sortedSuppressions.forEach { put(JSONObject(BiohackJsonCodec.encodeFoodSuppression(it))) } })
            put("presets", JSONArray().apply { sortedPresets.forEach { put(JSONObject(BiohackJsonCodec.encodePreset(it))) } })
            put("doseCaptures", JSONArray(snap.captures.map { it.json() }))
            put("recoveries", JSONObject(snap.recoveries))
            put("inventory", JSONArray().apply { sortedInventory.forEach { put(JSONObject(BiohackJsonCodec.encodeInventory(it))) } })
        }
        val canonicalPayload = canonicalizeJsonValue(payload)
        val sha256 = sha256Hex(canonicalPayload)
        return "{\n" +
            "  \"format\": \"$BACKUP_FORMAT\",\n" +
            "  \"schemaVersion\": $BACKUP_SCHEMA_VERSION,\n" +
            "  \"exportedAtMs\": $nowMs,\n" +
            "  \"sha256\": \"$sha256\",\n" +
            "  \"payload\": $canonicalPayload\n" +
            "}\n"
    }

    fun importVaultJson(store: InMemoryBiohackStore, json: String): BiohackRestoreSummary {
        if (json.isBlank()) throw BiohackBackupException("Biohack vault JSON is empty")
        val root = try { JSONObject(json) } catch (e: Exception) {
            throw BiohackBackupException("Malformed Biohack vault JSON: ${e.message}", e)
        }
        val format = root.optString("format", "")
        val validFormats = setOf(BACKUP_FORMAT_V1, BACKUP_FORMAT_V2, BACKUP_FORMAT_V3, BACKUP_FORMAT_V4, BACKUP_FORMAT_V5, BACKUP_FORMAT)
        if (format.isNotEmpty() && format !in validFormats) {
            throw BiohackBackupException("Unsupported Biohack vault format: '$format'")
        }
        if (!root.has("schemaVersion")) throw BiohackBackupException("Biohack vault missing required field: schemaVersion")
        val version = root.getInt("schemaVersion")
        if (version !in 1..6) throw BiohackBackupException("Unsupported Biohack vault schemaVersion: $version")
        val exportedAtMs = root.getLong("exportedAtMs")
        val expectedSha = root.optString("sha256", "").lowercase(Locale.US)
        val payload = root.optJSONObject("payload") ?: throw BiohackBackupException("Biohack vault missing payload object")
        val actualSha = sha256Hex(canonicalizeJsonValue(payload))
        if (expectedSha.length != 64 || expectedSha != actualSha) {
            throw BiohackBackupException("Biohack vault checksum mismatch (expected $expectedSha, got $actualSha)")
        }
        val stack = decodeArr(payload.optJSONArray("stack")) { BiohackJsonCodec.decodeStack(it.toString()) }
        val rawDoses = decodeArr(payload.optJSONArray("doses")) { it.getString("id") to it.toString() }
        val doses = rawDoses.map { BiohackJsonCodec.decodeDose(it.second) }
        val captures = if (version >= 5) decodeArr(payload.getJSONArray("doseCaptures"), DoseCaptureRecord::decode) else emptyList()
        val protocols = decodeArr(payload.optJSONArray("protocols")) { BiohackJsonCodec.decodeTrial(it.toString()) }
        val obsCount = (payload.optJSONArray("observations") ?: payload.optJSONArray("dailyLogs"))?.length()
            ?: protocols.sumOf { it.baselineObservations.size + it.activeObservations.size + it.washoutObservations.size }
        val evidence = decodeArr(payload.optJSONArray("evidenceLedger")) { BiohackJsonCodec.decodeEvidence(it.toString()) }
        val metabolic = decodeArr(payload.optJSONArray("metabolicLogs")) { BiohackJsonCodec.decodeMetabolic(it.toString()) }
        val sailing = decodeArr(payload.optJSONArray("sailingSessions")) { BiohackJsonCodec.decodeSailing(it.toString()) }
        val panels = decodeArr(payload.optJSONArray("biomarkerPanels")) { BiohackJsonCodec.decodePanel(it.toString()) }
        val customCompounds = decodeArr(payload.optJSONArray("customCompounds")) { BiohackJsonCodec.decodeCustomCompound(it.toString()) }
        val schedules = decodeArr(payload.optJSONArray("schedules")) {
            BiohackStoreValidation.validateSchedule(BiohackJsonCodec.decodeSchedule(it.toString()), customCompounds)
        }
        val overrides = decodeArr(payload.optJSONArray("compoundOverrides")) {
            BiohackStoreValidation.validateAndNormalizeOverride(BiohackJsonCodec.decodeCompoundOverride(it.toString()), customCompounds)
        }
        val doseNotes = decodeArr(payload.optJSONArray("doseNotes")) { BiohackJsonCodec.decodeDoseNote(it.toString()) }
        val suppressions = decodeArr(payload.optJSONArray("foodSuppressions")) { BiohackJsonCodec.decodeFoodSuppression(it.toString()) }
        val presets = decodeArr(payload.optJSONArray("presets")) { BiohackJsonCodec.decodePreset(it.toString()) }
        val inventory = decodeArr(payload.optJSONArray("inventory")) { BiohackJsonCodec.decodeInventory(it.toString()) }
        val recoveries = payload.optJSONObject("recoveries")?.let { rows ->
            rows.keys().asSequence().associateWith { rows.getString(it) }
        }.orEmpty()
        store.applyVaultStateForTest(
            capturesList = captures, rawDosesMap = rawDoses.toMap(), stackList = stack, dosesList = doses,
            doseNotesList = doseNotes, suppressionsList = suppressions, customCompoundsList = customCompounds,
            schedulesList = schedules, overridesList = overrides, presetsList = presets, inventoryList = inventory,
            trialsList = protocols, evidenceList = evidence, metabolicList = metabolic, sailingList = sailing,
            panelsList = panels, recoveriesMap = emptyMap(),
        )
        return BiohackRestoreSummary(
            schemaVersion = version, exportedAtMs = exportedAtMs, stackCount = stack.size, doseCount = doses.size,
            protocolCount = protocols.size, observationCount = obsCount, evidenceCount = evidence.size,
            metabolicCount = metabolic.size, sailingCount = sailing.size, biomarkerPanelCount = panels.size,
            scheduleCount = schedules.size, customCompoundCount = customCompounds.size,
            compoundOverrideCount = overrides.size, doseNoteCount = doseNotes.size,
            foodSuppressionCount = suppressions.size, presetCount = presets.size, inventoryCount = inventory.size,
        )
    }

    private inline fun <T> decodeArr(arr: JSONArray?, decode: (JSONObject) -> T): List<T> {
        if (arr == null) return emptyList()
        return List(arr.length()) { decode(arr.getJSONObject(it)) }
    }

    private fun canonicalizeJsonValue(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> {
            val keys = value.keys().asSequence().toList().sorted()
            keys.joinToString(",", "{", "}") { k -> "${jsonQuote(k)}:${canonicalizeJsonValue(value.get(k))}" }
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonicalizeJsonValue(value.get(it)) }
        is String -> jsonQuote(value)
        is Boolean -> if (value) "true" else "false"
        is Number -> {
            val d = value.toDouble()
            if (value is Int || value is Long || value is Short || value is Byte) value.toString()
            else if (d.isFinite() && d == d.toLong().toDouble() && !value.toString().contains('E', ignoreCase = true)) d.toLong().toString()
            else value.toString()
        }
        else -> jsonQuote(value.toString())
    }

    private fun jsonQuote(s: String): String = buildString(s.length + 2) {
        append('"')
        for (ch in s) when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) append(String.format(Locale.US, "\\u%04x", ch.code)) else append(ch)
        }
        append('"')
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
