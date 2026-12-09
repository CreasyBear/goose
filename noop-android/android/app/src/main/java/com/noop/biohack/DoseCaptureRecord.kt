package com.noop.biohack

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.noop.biohack.pk.DoseSessionNote
import org.json.JSONArray
import org.json.JSONObject

/** The facts at capture time stay attached to the occurrence through corrections and retirement. */
internal class UnknownSupplyHistory(message: String) : IllegalStateException(message)

internal data class DoseCaptureRecord(
    val original: DoseEvent,
    val stockBefore: PkInventoryItem?,
    val applied: Double,
    val counterReplaced: Boolean = false,
    val retirement: String? = null,
    val deletedDose: DoseEvent? = null,
    val deletedNotes: List<DoseSessionNote> = emptyList(),
    val deletedRaw: String? = null,
    val journalOnly: Boolean = false,
    val previousSuppression: PkFoodSuppression? = null,
    val deletionSuppression: PkFoodSuppression? = null,
) {
    init {
        require(applied.isFinite() && applied in 0.0..(stockBefore?.remainingAmount ?: 0.0))
    }

    val stockEffect: Pair<PkInventoryItem, Double>? get() = stockBefore?.let { it to applied }

    /** A scheduled slot the wearer logged and then undid: confirming that slot again is a new log, not a replay. */
    fun isUndoneSlot(slotKey: String): Boolean = retirement != null && original.externalRefId == slotKey

    fun verifyReplay(event: DoseEvent) {
        check(retirement == null) { "This dose was removed." }
        require(event == original) { "The saved dose uses different details." }
    }

    fun creditedStock(current: PkInventoryItem?): PkInventoryItem? {
        if (applied == 0.0) return null
        val before = checkNotNull(stockBefore)
        if (counterReplaced || current == null || current.unitLabel != before.unitLabel) {
            throw UnknownSupplyHistory("The supply counter was replaced. Its previous debit cannot be returned.")
        }
        val balance = current.remainingAmount + applied
        return if (current.remainingAmount == before.remainingAmount - applied) before
        else current.copy(remainingAmount = balance)
    }

    fun reappliedStock(current: PkInventoryItem?): PkInventoryItem? {
        if (applied == 0.0 || journalOnly) return null
        check(!counterReplaced && current != null && current.unitLabel == stockBefore?.unitLabel &&
            current.remainingAmount >= applied) { "The supply is no longer available for this dose." }
        return current.copy(remainingAmount = current.remainingAmount - applied)
    }

    fun json(): JSONObject = JSONObject().apply {
        put("original", JSONObject(BiohackJsonCodec.encodeDose(original)))
        stockBefore?.let { put("stockBefore", JSONObject(BiohackJsonCodec.encodeInventory(it))) }
        put("applied", applied)
        put("counterReplaced", counterReplaced)
        retirement?.let { put("retirement", it) }
        deletedDose?.let { put("deletedDose", JSONObject(BiohackJsonCodec.encodeDose(it))) }
        deletedRaw?.let { put("deletedRaw", it) }
        if (journalOnly) put("journalOnly", true)
        previousSuppression?.let { put("previousSuppression", JSONObject(BiohackJsonCodec.encodeFoodSuppression(it))) }
        deletionSuppression?.let { put("deletionSuppression", JSONObject(BiohackJsonCodec.encodeFoodSuppression(it))) }
        put("deletedNotes", JSONArray().also { notes ->
            deletedNotes.forEach { notes.put(JSONObject(BiohackJsonCodec.encodeDoseNote(it))) }
        })
    }

    companion object {
        fun atCapture(event: DoseEvent, stock: PkInventoryItem?, presets: List<PkPreset>): DoseCaptureRecord {
            val requested = stock?.let { BiohackStoreValidation.computeInventoryDecrement(event, it, presets) } ?: 0.0
            val before = stock?.remainingAmount ?: 0.0
            return DoseCaptureRecord(event, stock, appliedDoseDebit(before, requested))
        }

        fun decode(json: JSONObject): DoseCaptureRecord {
            val notes = json.getJSONArray("deletedNotes")
            return DoseCaptureRecord(
                BiohackJsonCodec.decodeDose(json.getJSONObject("original").toString()),
                json.optJSONObject("stockBefore")?.let { BiohackJsonCodec.decodeInventory(it.toString()) },
                json.getDouble("applied"), json.getBoolean("counterReplaced"),
                json.optString("retirement").takeIf { it.isNotEmpty() },
                json.optJSONObject("deletedDose")?.let { BiohackJsonCodec.decodeDose(it.toString()) },
                (0 until notes.length()).map { BiohackJsonCodec.decodeDoseNote(notes.getJSONObject(it).toString()) },
                json.optString("deletedRaw").takeIf { it.isNotEmpty() }, json.optBoolean("journalOnly"),
                json.optJSONObject("previousSuppression")?.let { BiohackJsonCodec.decodeFoodSuppression(it.toString()) },
                json.optJSONObject("deletionSuppression")?.let { BiohackJsonCodec.decodeFoodSuppression(it.toString()) },
            )
        }
    }
}

internal object DoseCaptureLedger {
    fun create(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE pk_intake_recovery (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        db.execSQL("CREATE TABLE pk_dose_captures (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, payload TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_pk_capture_compound ON pk_dose_captures(compound_id)")
    }

    fun get(db: SQLiteDatabase, id: String): DoseCaptureRecord? =
        db.rawQuery("SELECT payload FROM pk_dose_captures WHERE id = ?", arrayOf(id)).use {
            if (it.moveToFirst()) DoseCaptureRecord.decode(JSONObject(it.getString(0))) else null
        }

    fun list(db: SQLiteDatabase, compound: String? = null): List<DoseCaptureRecord> {
        val sql = "SELECT payload FROM pk_dose_captures" + if (compound == null) " ORDER BY id" else " WHERE compound_id = ?"
        return db.rawQuery(sql, compound?.let { arrayOf(it) }).use { cursor ->
            buildList { while (cursor.moveToNext()) add(DoseCaptureRecord.decode(JSONObject(cursor.getString(0)))) }
        }
    }

    fun put(db: SQLiteDatabase, record: DoseCaptureRecord) {
        val values = ContentValues().apply {
            put("id", record.original.id)
            put("compound_id", BiohackStoreValidation.normalizeCompoundKey(record.original.compoundId))
            put("payload", record.json().toString())
        }
        check(db.replaceOrThrow("pk_dose_captures", null, values) != -1L)
    }
}

internal fun correctedDosePayload(raw: String, before: DoseEvent, after: DoseEvent): String {
    val old = JSONObject(BiohackJsonCodec.encodeDose(before))
    val new = JSONObject(BiohackJsonCodec.encodeDose(after))
    val result = JSONObject(raw)
    for (key in (old.keys().asSequence() + new.keys().asSequence()).toSet()) {
        if (old.opt(key) != new.opt(key)) {
            if (new.has(key)) result.put(key, new.get(key)) else result.remove(key)
        }
    }
    return result.toString()
}

internal class StackChangedException(message: String) : IllegalStateException(message)

/** Runs under the writer's lock/transaction. A replay must match the whole original capture. */
internal fun prepareDoseStack(
    recipe: StackRecipe, events: List<DoseEvent>, captured: (String) -> DoseCaptureRecord?,
    saved: (String) -> DoseEvent?, history: () -> List<DoseStack>,
): List<DoseEvent> {
    require(events.isNotEmpty() && events.all { it.stack == null && it.sourceKind == com.noop.biohack.pk.DoseSourceKind.MANUAL })
    val ids = events.map { it.id }
    val previous = captured(ids.first())?.original?.stack
    if (previous != null) {
        require(previous.recipe == recipe && previous.memberIds == ids) { "This stack was saved with different members." }
        val stillLogged = ids.mapNotNull(saved)
        if (stillLogged.size != ids.size) {
            throw StackChangedException("${previous.recipe.name} has changed. ${stillLogged.size} of ${ids.size} members remain logged.")
        }
        for (event in events) {
            val record = requireNotNull(captured(event.id))
            record.verifyReplay(event.copy(stack = previous))
            if (saved(event.id) != record.original) throw StackChangedException("${recipe.name} was already logged and a member has been edited.")
        }
        return emptyList()
    }
    require(ids.none { captured(it) != null || saved(it) != null }) { "A member ID already belongs to another entry." }
    val recipes = history().filter { it.recipe.name == recipe.name }
    val version = recipes.firstOrNull { it.recipe == recipe }?.version ?: ((recipes.maxOfOrNull { it.version } ?: 0) + 1)
    val stack = DoseStack(recipe, version, ids)
    return events.map { it.copy(stack = stack) }
}
