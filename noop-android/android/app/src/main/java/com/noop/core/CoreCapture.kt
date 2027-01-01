package com.noop.core

import com.noop.biohack.BiohackStore
import com.noop.biohack.DoseEvent
import com.noop.biohack.StackRecipe
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.isFoodDerived
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.UnitFamily
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Repeat can say "without amount", but cannot express a quantity in the wearer's own unit. */
internal val DoseEvent.canRepeatDose: Boolean
    get() = journalQuantity == null && unreadable == null && recordedRoute != null

/** Quick Log needs a numeric amount and a recorded route to fill the form. */
internal val DoseEvent.isUsualDose: Boolean
    get() = canRepeatDose && !doseUnknown && doseAmount > 0.0 && doseAmount.isFinite()

internal sealed interface CaptureCommand {
    data class Dose(val template: DoseEvent) : CaptureCommand
    data class Stack(val recipe: StackRecipe, val members: List<DoseEvent>) : CaptureCommand
    data class Meal(val items: List<JSONObject>) : CaptureCommand
    data class Journal(val question: String) : CaptureCommand
    data object CopyYesterday : CaptureCommand
}

internal data class CaptureChoice(val label: String, val command: CaptureCommand)
internal data class CaptureSuggestions(
    val choices: List<CaptureChoice>,
    val habits: List<String> = emptyList(),
    val canCopy: Boolean = false,
)

/** Undo owns only the writes in this gesture. A retry skips writes already undone. */
internal class CaptureUndo(private val reverse: List<() -> Unit>) {
    constructor(reverse: () -> Unit) : this(listOf(reverse))

    private var next = 0
    fun perform() {
        while (next < reverse.size) {
            reverse[next]()
            next++
        }
    }
}

internal sealed interface CapturePill {
    val label: String
    val at: Long
    val amount: Double?
    val unit: String

    data class Dose(val event: DoseEvent) : CapturePill {
        override val label get() = event.compoundName
        override val at get() = event.takenAtEpochSec
        override val amount get() = event.doseAmount.takeUnless { event.doseUnknown }
        override val unit get() = event.doseUnit.symbol
    }

    data class Meal(val id: String, val ref: RecordRef, override val label: String, override val amount: Double?) : CapturePill {
        override val at get() = ref.timestamp
        override val unit get() = "g"
    }
}

internal data class CapturePillChange(val item: CapturePill?, val undo: CaptureUndo)

/** Blocking JNI adapter; callers run it off Main. The Swift writer never receives a dose mutation. */
internal class CoreCapture(
    private val doseStore: () -> BiohackStore,
    private val zone: ZoneId,
    private val rpc: (String, String) -> String? = { op, args ->
        if (CoreRuntime.available) CoreRuntime.call(op, args) else null
    },
    private val notifyCore: () -> Unit = CoreRuntime::noteDataChanged,
) {
    fun suggestions(
        day: LocalDate,
        at: Long,
        stacks: List<CaptureChoice>,
        habits: List<String>,
    ): CaptureSuggestions {
        val history = history(day).filter { it.isUsualDose && it.takenAtEpochSec <= at }
        val recentDoses = history.asReversed().distinctBy { it.compoundId }.take(LIMIT).map(::doseChoice)
        val reply = try {
            suggest(day, at, history, stacks, habits)
        } catch (_: Unavailable) {
            // Without core there is no ranker or copy diff. Preserve canonical dose recency order.
            return CaptureSuggestions((recentDoses + stacks).take(LIMIT))
        }
        val candidates = history.asReversed()
        val ranked = buildList {
            for (entry in reply.objects("recents")) {
                val template = entry.getJSONObject("item")
                val choice = template.optJSONObject("meal")?.getJSONObject("_0")?.let { meal ->
                    CaptureChoice(meal.getString("name"), CaptureCommand.Meal(listOf(meal)))
                } ?: lookupDose(template, candidates)?.let(::doseChoice)
                if (choice != null) add(choice to entry.getDouble("score"))
            }
            val stacksById = stacks.associateBy { (it.command as CaptureCommand.Stack).recipe.signature }
            for (entry in reply.objects("stacks")) {
                stacksById[entry.getJSONObject("stack").getString("id")]?.let { add(it to entry.getDouble("score")) }
            }
        }.sortedByDescending { it.second }.map { it.first }
        val habitAnswers = reply.objects("journalHabits").filter { it.getBoolean("isDefault") }
            .map { it.getJSONObject("habit").getString("question") }
        return CaptureSuggestions(ranked, habitAnswers, reply.getJSONArray("copyYesterday").length() > 0)
    }

    fun quickLog(command: CaptureCommand, day: LocalDate, at: Long): CaptureUndo = when (command) {
        is CaptureCommand.Dose -> {
            val source = command.template
            val store = doseStore()
            check(source.canRepeatDose && store.getDoseById(source.id) == source) {
                "This dose cannot be repeated. Choose a dose again."
            }
            insertDoses(listOf(source.asNewDose(at)), store = store)
        }
        is CaptureCommand.Stack -> insertDoses(command.members.map { it.asNewDose(at) }, command.recipe)
        is CaptureCommand.Meal -> coreLog(JSONObject().put("kind", "meal").put("at", instant(at))
            .put("items", JSONArray(command.items))) ?: error("Nothing was saved.")
        is CaptureCommand.Journal -> coreLog(JSONObject().put("kind", "journal").put("day", day.toString())
            .put("habit", habit(command.question))) ?: error("Nothing was saved.")
        CaptureCommand.CopyYesterday -> copyYesterday(day, at)
    }

    fun dosePill(id: String): CapturePill.Dose = CapturePill.Dose(
        checkNotNull(doseStore().getDoseById(id)) { "This dose is no longer saved." },
    )

    fun mealHandles(day: LocalDate): Map<String, RecordRef> {
        val meals = call("capture.dayHandles", JSONObject().put("day", day.toString())).getJSONObject("meals")
        return meals.keys().asSequence().associateWith { readRef(meals.getJSONObject(it)) }
    }

    fun nudgeTime(item: CapturePill, deltaMinutes: Int = 0, newAmount: Double? = null, exactAt: Long? = null): CapturePillChange =
        when (item) {
            is CapturePill.Meal -> mealChange(item, JSONObject().put("deltaMinutes", deltaMinutes)
                .put("newAmount", newAmount).put("exactEpochSeconds", exactAt), newAmount)
            is CapturePill.Dose -> {
                val store = doseStore()
                val old = item.event
                check(store.getDoseById(old.id) == old) { "This dose has changed. Reopen it to edit." }
                val at = exactAt ?: (item.at + deltaMinutes * 60L)
                val amount = newAmount ?: old.doseAmount
                val changed = old.copy(
                    takenAtEpochSec = at,
                    utcOffsetSeconds = if (at == item.at) old.utcOffsetSeconds else offset(at),
                    doseAmount = amount,
                    doseMg = if (newAmount != null && old.doseUnit.family == UnitFamily.MASS) amount * old.doseUnit.toCanonicalFactor else old.doseMg,
                )
                store.updateDose(changed)
                val saved = checkNotNull(store.getDoseById(old.id))
                CapturePillChange(CapturePill.Dose(saved), CaptureUndo {
                    check(store.getDoseById(old.id) == saved) { "This dose has a newer change. It was kept." }
                    store.updateDose(old)
                })
            }
        }

    fun delete(item: CapturePill): CapturePillChange = when (item) {
        is CapturePill.Meal -> mealChange(item, JSONObject().put("deltaMinutes", 0).put("delete", true))
        is CapturePill.Dose -> {
            val store = doseStore()
            val id = item.event.id
            check(store.getDoseById(id) == item.event) { "This dose has changed. Reopen it to edit." }
            val ticket = UUID.randomUUID().toString()
            check(store.deleteDoseForUndo(id, ticket)) { "This dose could not be deleted." }
            CapturePillChange(null, CaptureUndo { check(store.restoreDeletedDose(id, ticket)) { "This dose could not be restored." } })
        }
    }

    private fun mealChange(item: CapturePill.Meal, args: JSONObject, newAmount: Double? = null): CapturePillChange {
        val reply = call("capture.nudgeTime", args.put("recordRef", item.ref.toJson()), changingAmount = newAmount != null)
        check(reply.getBoolean("updated")) { "This food entry has changed. Reopen it to edit." }
        notifyCore()
        return CapturePillChange(reply.optJSONObject("recordRef")?.let { item.copy(ref = readRef(it), amount = newAmount ?: item.amount) },
            coreUndo(reply.getJSONObject("undoToken")))
    }

    private fun copyYesterday(day: LocalDate, at: Long): CaptureUndo {
        // Re-read the diff, not the sheet's possibly stale preview. Each store owns its own writes.
        val history = history(day)
        val copy = suggest(day, at, history, emptyList(), emptyList()).objects("copyYesterday")
        val hostWrites = copy.mapNotNull { event ->
            val template = event.getJSONObject("item")
            if (!template.has("dose")) null else {
                val epoch = event.getJSONObject("at").getLong("utcSeconds")
                checkNotNull(lookupDose(template, history.asReversed())) { "A dose from yesterday has changed." }.asNewDose(epoch)
            }
        }
        val foodUndo = if (copy.any { it.getJSONObject("item").has("meal") }) {
            // Omitting host history makes this an atomic food-only copy rechecked within WhoopStore.
            coreLog(JSONObject().put("kind", "copyYesterday").put("day", day.toString()))
        } else null
        val doseUndo = try {
            hostWrites.takeIf { it.isNotEmpty() }?.let { insertDoses(it) }
        } catch (error: Exception) {
            try {
                foodUndo?.perform()
            } catch (rollback: Exception) {
                throw IllegalStateException("Copy did not finish and some items may have been saved. Check the day before retrying.", rollback)
            }
            throw error
        }
        check(foodUndo != null || doseUndo != null) { "Everything from yesterday is already logged." }
        return CaptureUndo(listOfNotNull(doseUndo, foodUndo).map { it::perform })
    }

    private fun insertDoses(events: List<DoseEvent>, recipe: StackRecipe? = null, store: BiohackStore = doseStore()): CaptureUndo {
        if (recipe != null) {
            check(store.logDoseStack(recipe, events)) { "This stack could not be saved." }
        } else {
            val inserted = ArrayList<DoseEvent>(events.size)
            try {
                for (event in events) {
                    store.logDose(event)
                    inserted.add(event)
                }
            } catch (error: Exception) {
                try {
                    for (event in inserted.asReversed()) check(store.deleteDose(event.id))
                } catch (rollback: Exception) {
                    throw IllegalStateException("Some doses may have been saved. Check the day before retrying.", rollback)
                }
                throw error
            }
        }
        val written = events.map { checkNotNull(store.getDoseById(it.id)) }
        return CaptureUndo(written.map { dose ->
            {
                check(store.getDoseById(dose.id) == dose) { "A logged dose has changed. It was kept." }
                check(store.deleteDose(dose.id)) { "This dose could not be undone." }
            }
        })
    }

    private fun coreLog(args: JSONObject): CaptureUndo? {
        val token = call("capture.quickLog", args).optJSONObject("undoToken") ?: return null
        notifyCore()
        return coreUndo(token)
    }

    private fun coreUndo(token: JSONObject) = CaptureUndo {
        val reply = call("capture.undo", JSONObject().put("undoToken", token))
        check(reply.getBoolean("undone")) { "This entry has a newer change. It was kept." }
        notifyCore()
    }

    private fun history(day: LocalDate): List<DoseEvent> = doseStore().dosesForWindow(
        day.minusDays(60).atStartOfDay(zone).toEpochSecond(), day.plusDays(2).atStartOfDay(zone).toEpochSecond() - 1,
    ).filter { !it.doseUnknown && it.doseAmount > 0 && !it.sourceKind.isFoodDerived }
        .sortedBy { it.takenAtEpochSec }

    private fun suggest(day: LocalDate, at: Long, history: List<DoseEvent>, stacks: List<CaptureChoice>, habits: List<String>): JSONObject {
        val now = Instant.ofEpochSecond(at).atZone(zone).toLocalTime()
        return call("capture.suggestions", JSONObject().put("day", day.toString())
            .put("hourOfDay", now.toSecondOfDay() / 3600.0).put("limit", LIMIT)
            .put("doseHistory", JSONArray(history.map {
                JSONObject().put("item", doseTemplate(it)).put("at", instant(it.takenAtEpochSec, it.utcOffsetSeconds))
            }))
            .put("stacks", JSONArray(stacks.map { choice ->
                val stack = choice.command as CaptureCommand.Stack
                JSONObject().put("id", stack.recipe.signature).put("name", choice.label)
                    .put("items", JSONArray(stack.members.map(::doseTemplate)))
            }))
            .put("journalHabits", JSONArray(habits.map(::habit))))
    }

    private fun doseTemplate(event: DoseEvent): JSONObject {
        val (unit, value) = canonical(event)
        val dose = JSONObject().put("compoundId", event.compoundId)
            .put("amount", JSONObject().put("unit", unit).put("value", value))
        return JSONObject().put("dose", JSONObject().put("_0", dose))
    }

    private fun lookupDose(item: JSONObject, history: List<DoseEvent>): DoseEvent? {
        val dose = item.optJSONObject("dose")?.getJSONObject("_0") ?: return null
        val id = dose.getString("compoundId")
        val amount = dose.getJSONObject("amount")
        val unit = amount.getString("unit")
        val value = amount.getDouble("value")
        return history.firstOrNull { event ->
            event.compoundId == id && canonical(event).let { it.first == unit && it.second == value }
        }
    }

    private fun canonical(event: DoseEvent): Pair<String, Double> {
        val quantity = DoseQuantity(event.doseAmount, event.doseUnit)
        val unit = when (quantity.family) {
            UnitFamily.MASS -> "milligrams"
            UnitFamily.VOLUME -> "milliliters"
            UnitFamily.ACTIVITY -> "internationalUnits"
        }
        return unit to quantity.toCanonical()
    }

    private fun DoseEvent.asNewDose(at: Long) = copy(id = UUID.randomUUID().toString(), takenAtEpochSec = at,
        utcOffsetSeconds = offset(at), scheduleId = null, sourceKind = DoseSourceKind.MANUAL, externalRefId = null,
        userModified = false, stack = null)

    private fun instant(epoch: Long, capturedOffset: Int? = null) = JSONObject().put("utcSeconds", epoch)
        .put("tzOffsetMinutes", (capturedOffset ?: offset(epoch)) / 60)

    private fun offset(epoch: Long) = zone.rules.getOffset(Instant.ofEpochSecond(epoch)).totalSeconds

    private fun call(op: String, args: JSONObject, changingAmount: Boolean = false): JSONObject {
        val raw = rpc(op, args.toString()) ?: throw Unavailable()
        val reply = JSONObject(raw)
        when (reply.optString("error")) {
            "" -> return reply
            "noStore" -> throw Unavailable()
            "journalAlreadyAnswered" -> error("That journal question already has an answer.")
            "invalidArguments" -> if (changingAmount) error("This amount could not be changed. The food needs a valid per-100 g nutrient basis to rescale nutrients.")
        }
        error("The capture store could not complete the change.")
    }

    private class Unavailable : IllegalStateException("The food and journal store is unavailable.")

    private companion object {
        const val LIMIT = 8

        fun doseChoice(event: DoseEvent) = CaptureChoice(
            "${event.compoundName} ${GooseFormatter.amount(event.doseAmount, event.doseUnit).text}", CaptureCommand.Dose(event),
        )

        fun habit(question: String) = JSONObject().put("question", question).put("defaultNo", true)

        fun readRef(json: JSONObject) = RecordRef(json.getString("kind"), json.getString("ownerId"),
            json.getString("recordId"), json.getLong("timestamp"))

        fun JSONObject.objects(key: String): List<JSONObject> = getJSONArray(key).let { arr ->
            List(arr.length()) { arr.getJSONObject(it) }
        }
    }
}
