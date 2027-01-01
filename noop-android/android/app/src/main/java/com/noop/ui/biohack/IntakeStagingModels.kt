package com.noop.ui.biohack

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.JournalQuantity
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkPreset
import com.noop.biohack.StackRecipe
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.Route
import com.noop.core.takesSite
import com.noop.data.JournalFoodItem
import com.noop.domain.GooseSessionClocks
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Explicit 5-state lifecycle for unified Food & Dose intake staging (`EMPTY -> STAGING -> COMMITTING -> COMMITTED -> UNDONE`). */
enum class IntakeStagingPhase { EMPTY, STAGING, COMMITTING, COMMITTED, UNDONE }

/** Returns `true` strictly for injectable or vial-reconstituted compounds so syringe math never clutters oral doses. */
internal fun isInjectableOrVialCompound(
    spec: PkCompoundSpec,
    presets: List<PkPreset> = emptyList(),
): Boolean {
    if (spec.defaultRoute.takesSite) return true
    if (spec.category == PkCompoundCategory.GLP1_INCRETIN && spec.defaultRoute != Route.ORAL) return true
    return presets.any { preset ->
        preset.compoundId.equals(spec.id, ignoreCase = true) &&
            preset.mode == PkPresetMode.VIAL_RECONSTITUTION
    }
}

/** Immutable commit receipt capturing every row and supply counter mutated by one atomic staging tray commit. */
data class UndoableCommitReceipt(
    val receiptId: String,
    val dayKey: String,
    val committedAtEpochMs: Long,
    /** In-app toast display timeout (strictly monotonic `uptimeMs`, default 5,000 ms). */
    val undoWindowMs: Long = IntakeCommitExecutor.UNDO_WINDOW_MS,
    val summaryLabel: String,
    val insertedDoseIds: List<String>,
    val insertedFoodIds: List<String>,
    val stockCount: Int = 0,
    val previousOverrides: Map<String, PkCompoundOverride?> = emptyMap(),
    val appliedOverrides: Map<String, PkCompoundOverride?> = emptyMap(),
    /** Authoritative persisted backend commit UTC ms (`[0, 900_000) ms` grace clock). */
    val commitUtcMs: Long = committedAtEpochMs,
    /** Authoritative persisted backend Undo deadline UTC ms (`commitUtcMs + 900_000`). */
    val undoDeadlineUtcMs: Long = commitUtcMs + IntakeCommitExecutor.BACKEND_UNDO_GRACE_MS,
    /** Monotonic `uptimeMs` when the in-app toast was created (separate from backend grace clock). */
    val toastCreatedUptimeMs: Long = 0L,
    /** Stable lifecycle `storeGeneration` pinned when the receipt was committed. */
    val expectedGeneration: Long? = null,
    /** Authoritative `stackCaptureId` for backend `biohack.undoStackBatch` resolution. */
    val stackCaptureId: String? = null,
) {
    internal var originDayKey: String = dayKey
    /** False for a notice of what cannot be undone. */
    internal var undoOffered = true
    internal var secondaryFailure: String? = null
    internal var pendingOption: UndoableCommitReceipt? = null
    internal var recoveryMessage by mutableStateOf<String?>(null)
    internal var releaseExpiredOffer: (suspend () -> Unit)? = null
    internal var boundRollback: (suspend (nowEpochMs: Long, enforceWindow: Boolean) -> IntakeUndoResult)? = null
    internal var boundFinish: (suspend () -> IntakeUndoResult)? = null
    internal val needsFinish: Boolean get() = boundFinish != null
    internal val expiresAtMs: Long get() = committedAtEpochMs + undoWindowMs

    internal fun remainingUndoSeconds(nowEpochMs: Long): Long {
        val remainingMs = expiresAtMs - nowEpochMs
        return if (remainingMs > 0) 1 + (remainingMs - 1) / 1_000 else 0
    }

    /** In-app toast display check using strictly monotonic `uptimeMs` (`5,000 ms`). */
    fun isToastDisplayOpen(nowUptimeMs: Long): Boolean {
        val elapsed = nowUptimeMs - toastCreatedUptimeMs
        return elapsed >= 0L && elapsed < undoWindowMs
    }

    /** Authoritative backend grace check using half-open `[0, 900_000) ms` persisted UTC milliseconds. */
    fun isBackendUndoWindowOpen(nowUtcMs: Long): Boolean {
        val elapsed = nowUtcMs - commitUtcMs
        return elapsed >= 0L && nowUtcMs < undoDeadlineUtcMs
    }

    /** Inline undo check using half-open `[0, undoWindowMs)` (5 s); backend 15 m grace uses [isBackendUndoWindowOpen]. */
    fun isUndoWindowOpen(nowEpochMs: Long): Boolean =
        nowEpochMs >= committedAtEpochMs && (nowEpochMs - committedAtEpochMs) < undoWindowMs

    // Compare against the commit on the journal's session clock. The notice lifetime uses elapsed time.
    suspend fun undo(nowEpochMs: Long = GooseSessionClocks.current().nowMs(), enforceWindow: Boolean = true): IntakeUndoResult {
        val rollback = boundRollback ?: return IntakeUndoResult.NoRollbackBound
        val result = try {
            rollback(nowEpochMs, enforceWindow && recoveryMessage == null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.undoFailure("Undo could not finish. Your recovery is saved.")
        }
        recoveryMessage = (result as? IntakeUndoResult.Failed)?.message
        return result
    }

    suspend fun finish(): IntakeUndoResult {
        val save = boundFinish ?: return IntakeUndoResult.NoRollbackBound
        val result = try {
            save()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.undoFailure("Saving could not finish. Your recovery is saved.")
        }
        recoveryMessage = (result as? IntakeUndoResult.Failed)?.message
        return result
    }
}

internal fun resolveActiveDayUndoReceipt(receipt: UndoableCommitReceipt?, activeDayKey: String): UndoableCommitReceipt? =
    receipt?.takeIf { it.originDayKey == activeDayKey }

/** Pure deterministic reducer for [IntakeStagingState]: zero side effects and zero DB writes. */
object IntakeStagingReducer {
    const val MAX_ITEM_COUNT: Int = 20

    private fun newDraftMember(item: StagedIntakeItem): StagedIntakeItem =
        if (item is StagedIntakeItem.Dose) item.copy(occurrenceId = "dose_${UUID.randomUUID()}") else item

    fun toggleStage(
        state: IntakeStagingState,
        item: StagedIntakeItem,
        takenAtEpochSec: Long,
        mealSlot: String? = null,
    ): IntakeStagingState = when (state) {
        is IntakeStagingState.Committing -> state
        is IntakeStagingState.Staging -> {
            if (state.items.any { it.key == item.key }) {
                val remaining = state.items.filterNot { it.key == item.key }
                if (remaining.isEmpty()) IntakeStagingState.Empty else state.copy(items = remaining)
            } else {
                state.copy(items = state.items + newDraftMember(item))
            }
        }
        IntakeStagingState.Empty, is IntakeStagingState.Committed, is IntakeStagingState.Undone ->
            IntakeStagingState.Staging(items = listOf(newDraftMember(item)), takenAtEpochSec = takenAtEpochSec, mealSlot = mealSlot)
    }

    fun stepItemCount(state: IntakeStagingState, key: String, delta: Int): IntakeStagingState {
        if (state !is IntakeStagingState.Staging || delta == 0) return state
        val idx = state.items.indexOfFirst { it.key == key }
        if (idx < 0) return state
        val target = state.items[idx]
        val nextCount = target.count + delta
        if (nextCount <= 0) {
            val remaining = state.items.filterNot { it.key == key }
            return if (remaining.isEmpty()) IntakeStagingState.Empty else state.copy(items = remaining)
        }
        val clamped = nextCount.coerceAtMost(MAX_ITEM_COUNT)
        val updated = when (target) {
            is StagedIntakeItem.Dose -> target.copy(count = clamped)
            is StagedIntakeItem.Food -> target.copy(count = clamped)
        }
        return state.copy(items = state.items.toMutableList().apply { set(idx, updated) })
    }

    fun updateDoseItem(
        state: IntakeStagingState,
        key: String,
        transform: (StagedIntakeItem.Dose) -> StagedIntakeItem.Dose,
    ): IntakeStagingState {
        if (state !is IntakeStagingState.Staging) return state
        val idx = state.items.indexOfFirst { it.key == key }
        if (idx < 0) return state
        val current = state.items[idx] as? StagedIntakeItem.Dose ?: return state
        return state.copy(items = state.items.toMutableList().apply { set(idx, transform(current)) })
    }

    fun updateFoodItem(
        state: IntakeStagingState,
        key: String,
        transform: (StagedIntakeItem.Food) -> StagedIntakeItem.Food,
    ): IntakeStagingState {
        if (state !is IntakeStagingState.Staging) return state
        val idx = state.items.indexOfFirst { it.key == key }
        if (idx < 0) return state
        val current = state.items[idx] as? StagedIntakeItem.Food ?: return state
        return state.copy(items = state.items.toMutableList().apply { set(idx, transform(current)) })
    }

    fun stageAll(
        state: IntakeStagingState,
        itemsToStage: List<StagedIntakeItem>,
        takenAtEpochSec: Long,
        mealSlot: String? = null,
    ): IntakeStagingState {
        if (itemsToStage.isEmpty()) return state
        return when (state) {
            is IntakeStagingState.Committing -> state
            is IntakeStagingState.Staging -> {
                val merged = LinkedHashMap<String, StagedIntakeItem>()
                for (existing in state.items) merged[existing.key] = existing
                for (incoming in itemsToStage) {
                    val existing = merged[incoming.key]
                    merged[incoming.key] = if (incoming is StagedIntakeItem.Dose && existing is StagedIntakeItem.Dose) {
                        incoming.copy(occurrenceId = existing.occurrenceId)
                    } else newDraftMember(incoming)
                }
                state.copy(items = merged.values.toList(), mealSlot = mealSlot ?: state.mealSlot)
            }
            IntakeStagingState.Empty, is IntakeStagingState.Committed, is IntakeStagingState.Undone -> {
                val deduped = LinkedHashMap<String, StagedIntakeItem>()
                for (incoming in itemsToStage) deduped[incoming.key] = newDraftMember(incoming)
                IntakeStagingState.Staging(items = deduped.values.toList(), takenAtEpochSec = takenAtEpochSec, mealSlot = mealSlot)
            }
        }
    }

    fun updateTimestamp(state: IntakeStagingState, takenAtEpochSec: Long): IntakeStagingState =
        if (state is IntakeStagingState.Staging) state.copy(takenAtEpochSec = takenAtEpochSec) else state

    fun updateMealSlot(state: IntakeStagingState, mealSlot: String?): IntakeStagingState =
        if (state is IntakeStagingState.Staging) state.copy(mealSlot = mealSlot) else state

    fun removeItem(state: IntakeStagingState, key: String): IntakeStagingState {
        if (state !is IntakeStagingState.Staging) return state
        val remaining = state.items.filterNot { it.key == key }
        return if (remaining.isEmpty()) IntakeStagingState.Empty else state.copy(items = remaining)
    }

    fun clear(state: IntakeStagingState): IntakeStagingState =
        if (state is IntakeStagingState.Committing) state else IntakeStagingState.Empty

    fun beginCommit(state: IntakeStagingState): IntakeStagingState =
        if (state is IntakeStagingState.Staging) IntakeStagingState.Committing(state.items, state.takenAtEpochSec, state.mealSlot, state.replay) else state

    fun markCommitted(state: IntakeStagingState, receipt: UndoableCommitReceipt): IntakeStagingState =
        if (state is IntakeStagingState.Committing) IntakeStagingState.Committed(receipt) else state

    fun markCommitFailed(state: IntakeStagingState): IntakeStagingState = when (state) {
        is IntakeStagingState.Committing -> if (state.items.isEmpty()) IntakeStagingState.Empty else IntakeStagingState.Staging(state.items, state.takenAtEpochSec, state.mealSlot, state.replay)
        else -> state
    }

    fun markUndone(state: IntakeStagingState, receipt: UndoableCommitReceipt): IntakeStagingState =
        if (state is IntakeStagingState.Committed) IntakeStagingState.Undone(receipt) else state

    fun formatPrimaryCtaLabel(items: List<StagedIntakeItem>): String {
        val foodCount = items.count { it is StagedIntakeItem.Food }
        val doseCount = items.count { it is StagedIntakeItem.Dose }
        val doseText = if (doseCount == 1) "1 Dose" else "$doseCount Doses"
        return when {
            foodCount > 0 && doseCount > 0 -> "Log Meal & $doseText"
            doseCount > 0 -> "Log $doseText"
            foodCount == 1 -> "Log Meal"
            foodCount > 1 -> "Log $foodCount Food Items"
            else -> "Log Intake"
        }
    }

    /**
     * A line for each compound that [items] hold more than once: `Tirzepatide twice: 5 mg and 5 mg, 10 mg together`. It is
     * read before the save. There is no sum when an amount is not recorded or the units do not add up.
     */
    fun sameCompoundLines(items: List<StagedIntakeItem>): List<String> = items.filterIsInstance<StagedIntakeItem.Dose>()
        // A form with no amount yet is not a dose.
        .filter { it.doseUnknown || it.journalQuantity != null || it.quantity.amount > 0.0 }
        .flatMap { dose -> List(dose.count) { dose } }
        .groupBy { it.compoundSpec.id.lowercase(Locale.US) }.values.filter { it.size > 1 }
        .map { doses ->
            val spec = doses.first().compoundSpec
            val amounts = doses.map { dose ->
                dose.journalQuantity?.toString()
                    ?: if (dose.doseUnknown) "an amount not recorded" else GooseFormatter.amount(dose.quantity.amount, dose.quantity.unit).text
            }
            val adds = doses.none { it.doseUnknown || it.journalQuantity != null } && doses.map { it.quantity.family }.toSet().size == 1
            val sum = if (!adds) null else doses.map { it.quantity }.sortedByDescending { it.unit.toCanonicalFactor }.reduce(DoseQuantity::plus)
            val times = if (doses.size == 2) "twice" else "${doses.size} times"
            "${formatConsumerCompoundName(spec.id, spec.name)} $times: ${amounts.dropLast(1).joinToString(", ")} and ${amounts.last()}" +
                sum?.let { ", ${GooseFormatter.amount(it.amount, it.unit).text} together" }.orEmpty()
        }

    fun formatCommittedSummaryLabel(items: List<StagedIntakeItem>): String {
        val foodCount = items.count { it is StagedIntakeItem.Food }
        val doseCount = items.count { it is StagedIntakeItem.Dose }
        val doseText = if (doseCount == 1) "1 Dose" else "$doseCount Doses"
        return when {
            foodCount > 0 && doseCount > 0 -> "Logged Meal & $doseText"
            doseCount > 0 -> "Logged $doseText"
            foodCount == 1 -> "Logged Meal"
            foodCount > 1 -> "Logged $foodCount Food Items"
            else -> "Logged Intake"
        }
    }
}

/** Pure-JVM `Saver` preserving cross-domain [IntakeStagingState] across configuration changes and process recreation. */
internal object IntakeStagingPersistence {
    val Saver: Saver<IntakeStagingState, String> = Saver(save = { encode(it) }, restore = { decode(it) })

    fun encode(state: IntakeStagingState): String {
        val (items, epochSec, mealSlot) = when (state) {
            is IntakeStagingState.Staging -> Triple(state.items, state.takenAtEpochSec, state.mealSlot)
            is IntakeStagingState.Committing -> Triple(state.items, state.takenAtEpochSec, state.mealSlot)
            else -> return ""
        }
        if (items.isEmpty()) return ""
        val arr = JSONArray()
        for (item in items) {
            when (item) {
                is StagedIntakeItem.Food -> arr.put(JSONObject().apply {
                    put("kind", "food")
                    put("key", item.key)
                    put("label", item.label)
                    put("grams", item.grams)
                    item.portionLabel?.let { put("portionLabel", it) }
                    put("origin", item.origin)
                    item.quickKcal?.let { put("quickKcal", it) }
                    item.quickProteinG?.let { put("quickProteinG", it) }
                    item.quickCarbsG?.let { put("quickCarbsG", it) }
                    item.quickFatG?.let { put("quickFatG", it) }
                    put("count", item.count)
                    item.item?.let { put("foodItem", encodeCoreFoodItem(it)) }
                })
                is StagedIntakeItem.Dose -> arr.put(JSONObject().apply {
                    put("kind", "dose")
                    put("occurrenceId", item.occurrenceId)
                    item.stackRecipe?.let { put("stackName", it.name); put("stackSignature", it.signature) }
                    item.enteredName?.let { put("enteredName", it) }
                    item.journalQuantity?.let { put("journalAmount", it.amount); put("journalUnit", it.unit) }
                    put("key", item.key)
                    put("label", item.label)
                    put("specJson", BiohackJsonCodec.encodeCustomCompound(item.compoundSpec))
                    put("amount", item.quantity.amount)
                    put("unit", item.quantity.unit.name)
                    put("route", item.route.name)
                    put("formulation", item.formulation.name)
                    put("fedState", item.fedState.name)
                    put("doseUnknown", item.doseUnknown)
                    put("note", item.note)
                    item.overrideHalfLifeHours?.let { put("overrideHalfLifeHours", it) }
                    item.scheduleId?.let { put("scheduleId", it) }
                    item.scheduleSlotKey?.let { put("scheduleSlotKey", it) }
                    put("sourceKind", item.sourceKind.name)
                    put("isInjectableOrVial", item.isInjectableOrVial)
                    put("count", item.count)
                    item.injectionSite?.let { put("injectionSite", it) }
                    item.injectionSiteSource?.let { put("injectionSiteSource", it) }
                    item.lotId?.let { put("lotId", it) }
                    item.presetId?.let { put("presetId", it) }
                    item.programId?.let { put("programId", it) }
                    item.scheduleStepIndex?.let { put("scheduleStepIndex", it) }
                })
            }
        }
        return JSONObject().apply {
            put("replay", state is IntakeStagingState.Committing || (state as? IntakeStagingState.Staging)?.replay == true)
            put("takenAtSec", epochSec)
            mealSlot?.let { put("mealSlot", it) }
            put("items", arr)
        }.toString()
    }

    fun decode(raw: String): IntakeStagingState {
        if (raw.isBlank()) return IntakeStagingState.Empty
        return try {
            val root = JSONObject(raw)
            val epochSec = root.getLong("takenAtSec")
            val mealSlot = root.optString("mealSlot", "").ifEmpty { null }
            val arr = root.optJSONArray("items") ?: return IntakeStagingState.Empty
            val items = ArrayList<StagedIntakeItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                when (obj.optString("kind")) {
                    "food" -> decodeFoodItem(obj)?.let(items::add)
                    "dose" -> decodeDoseItem(obj)?.let(items::add)
                }
            }
            if (items.isEmpty()) IntakeStagingState.Empty
            else IntakeStagingState.Staging(items, epochSec, mealSlot, root.optBoolean("replay", false))
        } catch (_: Throwable) {
            IntakeStagingState.Empty
        }
    }

    private fun encodeCoreFoodItem(item: JournalFoodItem): JSONObject = JSONObject().apply {
        put("rawJson", item.json.toString())
        put("id", item.id)
        put("source", item.source)
        put("name", item.name)
        item.brand?.let { put("brand", it) }
        item.servingG?.let { put("servingG", it) }
        item.servingLabel?.let { put("servingLabel", it) }
        put("per100g", JSONObject(item.per100g))
        item.barcode?.let { put("barcode", it) }
        item.estimatedFrom?.let { put("estimatedFrom", it) }
        put("estimatedCount", item.estimatedCount)
        item.nameEn?.let { put("nameEn", it) }
    }

    private fun decodeCoreFoodItem(obj: JSONObject): JournalFoodItem {
        val rawJson = try { JSONObject(obj.optString("rawJson", "{}")) } catch (_: Throwable) { JSONObject() }
        val per100Obj = obj.optJSONObject("per100g")
        val per100Map = buildMap {
            if (per100Obj != null) {
                val keys = per100Obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = per100Obj.optDouble(k)
                    if (v.isFinite()) put(k, v)
                }
            }
        }
        return JournalFoodItem(
            json = rawJson,
            id = obj.optString("id", ""),
            source = obj.optString("source", "search"),
            name = obj.optString("name", ""),
            brand = obj.optString("brand", "").ifEmpty { null },
            servingG = if (obj.has("servingG")) obj.optDouble("servingG").takeIf { it.isFinite() } else null,
            servingLabel = obj.optString("servingLabel", "").ifEmpty { null },
            per100g = per100Map,
            barcode = obj.optString("barcode", "").ifEmpty { null },
            estimatedFrom = obj.optString("estimatedFrom", "").ifEmpty { null },
            estimatedCount = obj.optInt("estimatedCount", 0),
            nameEn = obj.optString("nameEn", "").ifEmpty { null },
        )
    }

    private fun decodeFoodItem(obj: JSONObject): StagedIntakeItem.Food? {
        val key = obj.optString("key", "").trim().ifEmpty { return null }
        val item = obj.optJSONObject("foodItem")?.let(::decodeCoreFoodItem)
        return StagedIntakeItem.Food(
            key = key,
            label = obj.optString("label", key),
            item = item,
            grams = obj.optDouble("grams").takeIf { it.isFinite() && it > 0.0 }
                ?: if (item?.portionTotals == null) 100.0 else null,
            portionLabel = obj.optString("portionLabel", "").ifEmpty { null },
            origin = obj.optString("origin", "search"),
            quickKcal = if (obj.has("quickKcal")) obj.optDouble("quickKcal").takeIf { it.isFinite() } else null,
            quickProteinG = if (obj.has("quickProteinG")) obj.optDouble("quickProteinG").takeIf { it.isFinite() } else null,
            quickCarbsG = if (obj.has("quickCarbsG")) obj.optDouble("quickCarbsG").takeIf { it.isFinite() } else null,
            quickFatG = if (obj.has("quickFatG")) obj.optDouble("quickFatG").takeIf { it.isFinite() } else null,
            count = obj.optInt("count", 1).coerceAtLeast(1),
        )
    }

    private fun decodeDoseItem(obj: JSONObject): StagedIntakeItem.Dose? {
        val key = obj.optString("key", "").trim().ifEmpty { return null }
        val spec = BiohackJsonCodec.decodeCustomCompound(obj.getString("specJson"))
        // The unit the amount was staged in, whatever the compound's own is: a draw in mL stays in mL.
        val unit = DoseUnit.entries.firstOrNull { it.name == obj.optString("unit") } ?: spec.defaultDose.unit
        val amount = obj.optDouble("amount", spec.defaultDose.amount).takeIf { it.isFinite() && it >= 0.0 } ?: spec.defaultDose.amount
        return StagedIntakeItem.Dose(
            key = key,
            stackRecipe = if (obj.has("stackName")) StackRecipe(obj.getString("stackName"), obj.getString("stackSignature")) else null,
            occurrenceId = obj.optString("occurrenceId").ifBlank { "dose_${UUID.randomUUID()}" },
            compoundSpec = spec,
            label = obj.optString("label", spec.name),
            enteredName = obj.optString("enteredName").ifEmpty { null },
            journalQuantity = if (obj.has("journalUnit")) JournalQuantity(obj.getString("journalAmount"), obj.getString("journalUnit")) else null,
            quantity = DoseQuantity(amount, unit),
            route = Route.entries.firstOrNull { it.name == obj.optString("route") } ?: spec.defaultRoute,
            formulation = Formulation.entries.firstOrNull { it.name == obj.optString("formulation") } ?: spec.defaultFormulation,
            fedState = FedState.entries.firstOrNull { it.name == obj.optString("fedState") } ?: FedState.AUTO,
            doseUnknown = obj.optBoolean("doseUnknown", false),
            note = obj.optString("note", ""),
            overrideHalfLifeHours = if (obj.has("overrideHalfLifeHours")) obj.optDouble("overrideHalfLifeHours").takeIf { it.isFinite() && it > 0.0 } else null,
            scheduleId = obj.optString("scheduleId", "").ifEmpty { null },
            scheduleSlotKey = obj.optString("scheduleSlotKey", "").ifEmpty { null },
            sourceKind = DoseSourceKind.entries.firstOrNull { it.name == obj.optString("sourceKind") } ?: DoseSourceKind.MANUAL,
            isInjectableOrVial = obj.optBoolean("isInjectableOrVial", isInjectableOrVialCompound(spec)),
            count = obj.optInt("count", 1).coerceAtLeast(1),
            injectionSite = obj.optString("injectionSite").ifEmpty { null },
            injectionSiteSource = obj.optString("injectionSiteSource").ifEmpty { null },
            lotId = obj.optString("lotId").ifEmpty { null },
            presetId = obj.optString("presetId").ifEmpty { null },
            programId = obj.optString("programId").ifEmpty { null },
            scheduleStepIndex = if (obj.has("scheduleStepIndex")) obj.optInt("scheduleStepIndex") else null,
        )
    }
}
