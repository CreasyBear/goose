package com.noop.core

import com.noop.domain.GooseSessionClocks
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.BiohackFileGate
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Fork (DX23876), decision 2026-11-08: the food log from the shared core (`CoreFood.swift`). Search, the day,
 * logging, recipes, packs and the label reader all run in Swift; this only turns the JSON into Kotlin values.
 * Blocking; call off the main thread. Health Connect writing is [com.noop.ingest.FoodHealthConnect]'s.
 */
object CoreFood {
    /** A food, nutrients per 100 g under the canonical names (`energy_kcal`, `protein_g`, ...). */
    data class Item(
        val json: JSONObject, val id: String, val source: String, val name: String, val brand: String?,
        val servingG: Double?, val servingLabel: String?, val per100g: Map<String, Double>, val barcode: String?,
        val estimatedFrom: String? = null, val estimatedCount: Int = 0, val nameEn: String? = null,
    ) {
        val portionTotals: Map<String, Double>? = json.optJSONObject("portionTotals")?.let { CoreFood.numbers(it) }
        fun scaled(grams: Double?): Map<String, Double> =
            portionTotals ?: grams?.let { weight -> per100g.mapValues { it.value * weight / 100.0 } }.orEmpty()
    }

    data class Entry(
        val id: String, val loggedAt: Long, val day: String, val meal: String?, val foodId: String?, val name: String,
        val brand: String?, val grams: Double?, val portionLabel: String?, val totals: Map<String, Double>,
        val per100g: Map<String, Double>?, val origin: String, val healthId: String?,
    )

    /** [motif] names the still life the meal card shows (`FoodGroupMotif`), null without one. */
    data class Meal(val kind: String, val start: Long, val entries: List<Entry>, val totals: Map<String, Double>, val motif: String? = null)
    data class WeekDay(val day: String, val totals: Map<String, Double>) { val logged get() = totals.isNotEmpty() }
    data class ScorePart(val component: String, val points: Double, val amountPerDay: Double)
    data class Score(val score: Double, val parts: List<ScorePart>, val loggedDays: Int, val processedShare: Double?)
    data class Week(val days: List<WeekDay>, val loggedDays: Int, val score: Score?)
    data class Habit(val kind: String, val days: Int, val entries: List<Entry>, val motif: String?)
    data class SentencePoint(val nutrient: String, val plenty: Boolean, val watch: Boolean)
    data class Day(val day: String, val meals: List<Meal>, val totals: Map<String, Double>, val otherKcal: Double?, val otherSource: String?)
    data class Pack(val country: String, val iso: String, val rows: Int, val builtAt: String, val sha256: String)
    data class Label(val per100: Map<String, Double>, val servingAmount: Double?, val complete: Boolean)
    data class CartLine(
        val item: Item,
        val grams: Double?,
        val portionLabel: String? = null,
        val origin: String? = null,
        val photoId: String? = null,
        val portions: Int = 1,
    ) {
        internal fun toWire(): JSONObject = JSONObject().apply {
            put("item", item.json)
            grams?.let { put("grams", it) }
            if (portions != 1) put("portions", portions)
            portionLabel?.let { put("portionLabel", it) }
            origin?.takeIf { it.isNotBlank() }?.let { put("origin", it) }
            photoId?.takeIf { it.isNotBlank() }?.let { put("photoId", it) }
        }
    }
    data class ComboPart(
        val query: String,
        val item: Item,
        val suggestedGrams: Double,
        val portionLabel: String? = null,
    )
    data class ComboSuggestion(
        val label: String,
        val parts: List<ComboPart>,
    )
    data class SearchResult(
        val items: List<Item>,
        val combo: ComboSuggestion? = null,
    )

    private fun call(op: String, args: JSONObject = JSONObject()): JSONObject? {
        if (!CoreRuntime.available) return null
        val text = CoreRuntime.call(op, args.toString()) ?: return null
        if (text == "null") return null
        return runCatching { JSONObject(text) }.getOrNull()?.takeIf { !it.has("error") }
    }

    /** The user's dose journal, for the doses that meals give, which are the core's (`MealDoses`). Null [path] while it is shut. */
    class MealJournal(val path: String?)

    /**
     * Set wherever the core starts, also in the sample's process, where it is the sample's own journal. It asks the journal's
     * one door, so a shut journal is never opened from here. Null, as in a test or before the start has settled a restore,
     * means that the core is not asked about doses. A meal is saved and removed whatever it answers.
     */
    @Volatile internal var journal: (() -> MealJournal?)? = null

    /** A write of meals (`food.*`). With the journal open, the core works out the doses those meals give in the same call. */
    private fun <T> writingMeals(args: JSONObject, mine: MealJournal? = journal?.invoke(), run: () -> T): T {
        val dbPath = mine?.path ?: return run()
        val reading = GooseSessionClocks.current().capture()
        args.put("dbPath", dbPath)
            .put("zone", CoreGooseWire.encode(CoreGooseWire.ZoneRecord.of(reading.zone, reading.instant)))
            .put("nowEpochSec", reading.epochSec)
        return BiohackFileGate.journal.swiftSide(run).also { BiohackMutationSignal.noteCommitted() }
    }

    /**
     * Before a day is read ([dayIso]) and when the app starts (no day): the core works out the doses that meals give
     * (`biohack.mealDoses`). Answers the removals that can still be undone. Blocking.
     */
    fun settleMealDoses(context: Context, dayIso: String?): List<CoreBiohack.MealRemoval> {
        // While the journal is shut its door has raised the card, and the core is not asked.
        val dbPath = journal?.invoke()?.path ?: return emptyList()
        CoreRead.open(context)
        val answer = CoreBiohack.mealDoses(dbPath, dayIso)
        if (answer.changed > 0) BiohackMutationSignal.noteCommitted()
        return answer.removals
    }

    private fun numbers(json: JSONObject?): Map<String, Double> {
        if (json == null) return emptyMap()
        return json.keys().asSequence().associateWith { json.optDouble(it) }.filterValues { !it.isNaN() }
    }

    private fun JSONObject.text(key: String): String? = if (isNull(key) || !has(key)) null else optString(key).ifEmpty { null }
    private fun JSONObject.number(key: String): Double? = if (isNull(key) || !has(key)) null else optDouble(key).takeIf { !it.isNaN() }

    internal fun resolveDisplayName(
        name: String,
        nameEn: String?,
        language: String = Locale.getDefault().language,
    ): String {
        val english = nameEn?.trim()?.takeIf { it.isNotEmpty() }
        return if (!language.equals("de", ignoreCase = true) && english != null) english else name
    }

    fun item(json: JSONObject): Item = item(json, Locale.getDefault().language)

    internal fun item(json: JSONObject, language: String): Item {
        val rawName = json.optString("name")
        val nameEn = json.text("nameEn")?.trim()?.takeIf { it.isNotEmpty() }
        val displayName = resolveDisplayName(rawName, nameEn, language)
        val localizedJson = if (displayName != rawName) {
            JSONObject(json.toString()).put("name", displayName)
        } else {
            json
        }
        return Item(
            localizedJson, json.optString("id"), json.optString("source"), displayName, json.text("brand"),
            json.number("servingG"), json.text("servingLabel"), numbers(json.optJSONObject("per100g")), json.text("barcode"),
            json.text("estimatedFrom"), json.optJSONArray("estimatedKeys")?.length() ?: 0, nameEn,
        )
    }

    private fun entry(json: JSONObject) = Entry(
        json.optString("id"), json.optLong("loggedAt"), json.optString("day"), json.text("meal"), json.text("foodId"),
        json.optString("name"), json.text("brand"), json.number("grams"), json.text("portionLabel"),
        numbers(json.optJSONObject("totals")), json.optJSONObject("per100g")?.let(::numbers), json.optString("origin"),
        json.text("healthId"),
    )

    private fun items(json: JSONObject?, key: String = "items"): List<Item> {
        val array = json?.optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(::item) }
    }

    private fun entries(json: JSONObject?, key: String = "entries"): List<Entry> {
        val array = json?.optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(::entry) }
    }

    /** Builds the BLS search file on first use. */
    fun prepare(): Boolean = call("food.prepare")?.optBoolean("ok") == true

    internal fun parseSearchResult(
        json: JSONObject?,
        language: String = Locale.getDefault().language,
    ): SearchResult {
        if (json == null) return SearchResult(emptyList(), null)
        val array = json.optJSONArray("items")
        val parsedItems = if (array != null) {
            (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let { obj -> item(obj, language) } }
        } else {
            emptyList()
        }
        val comboObj = json.optJSONObject("combo")
        val combo = comboObj?.let { c ->
            val partsArr = c.optJSONArray("parts") ?: return@let null
            val parts = (0 until partsArr.length()).mapNotNull { idx ->
                val p = partsArr.optJSONObject(idx) ?: return@mapNotNull null
                val itemObj = p.optJSONObject("item") ?: return@mapNotNull null
                val grams = p.number("suggestedGrams")?.takeIf { it.isFinite() && it > 0.0 } ?: return@mapNotNull null
                ComboPart(
                    query = p.optString("query"),
                    item = item(itemObj, language),
                    suggestedGrams = grams,
                    portionLabel = p.text("portionLabel"),
                )
            }
            if (parts.size >= 2) {
                ComboSuggestion(
                    label = c.text("label") ?: parts.joinToString(" + ") { it.item.name },
                    parts = parts,
                )
            } else {
                null
            }
        }
        return SearchResult(parsedItems, combo)
    }

    fun searchWithCombo(query: String, limit: Int = 40): SearchResult =
        parseSearchResult(call("food.search", JSONObject().put("query", query).put("limit", limit)))

    fun search(query: String, limit: Int = 40): List<Item> =
        searchWithCombo(query, limit).items

    fun recents(): List<Pair<Item, Double?>> {
        val array = call("food.recents")?.optJSONArray("items") ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val row = array.optJSONObject(index) ?: return@mapNotNull null
            val item = row.optJSONObject("item")?.let(::item) ?: return@mapNotNull null
            item to row.number("lastGrams")
        }
    }

    fun favourites(): List<Item> = items(call("food.favourites"))
    fun own(): List<Item> = items(call("food.own")) + items(call("food.recipes"))

    fun setFavourite(item: Item, on: Boolean) {
        call("food.setFavourite", JSONObject().put("foodId", item.id).put("name", item.name).put("on", on))
    }

    fun barcode(code: String): Item? = call("food.barcode", JSONObject().put("code", code))?.let(::item)

    private val writeRevisionCounter = MutableStateFlow(0L)
    internal val writeRevisions = writeRevisionCounter.asStateFlow()

    /** Monotonic counter bumped on every local food mutation so cached `food.day` reads never go stale. */
    internal val writeRevision: Long
        get() = writeRevisionCounter.value

    private fun noteFoodMutated() {
        writeRevisionCounter.update { it + 1 }
    }

    fun day(day: String): Day? {
        if (!CoreRuntime.available) return null
        val rev = writeRevisionCounter.value
        return CoreReadCache.shared.getOrCompute(
            key = CoreReadCache.key("food.day", "$day:$rev"),
            estimateBytes = { d -> 256L + d.meals.sumOf { m -> 128L + m.entries.size * 256L } },
        ) { readDay(day) }
    }

    /** F1: one day straight from the core, for multi-day scans that must not evict [CoreReadCache.shared]. */
    internal fun dayUncached(day: String): Day? = if (!CoreRuntime.available) null else readDay(day)

    private fun readDay(day: String): Day? {
        val json = call("food.day", JSONObject().put("day", day)) ?: return null
        val meals = json.optJSONArray("meals") ?: return null
        return Day(json.optString("day"), (0 until meals.length()).mapNotNull { index ->
            val meal = meals.optJSONObject(index) ?: return@mapNotNull null
            Meal(meal.optString("kind"), meal.optLong("start"), entries(meal), numbers(meal.optJSONObject("totals")), meal.text("motif"))
        }, numbers(json.optJSONObject("totals")), json.number("otherKcal"), json.text("otherSource"))
    }

    @Synchronized
    fun logCart(
        lines: List<CartLine>,
        atEpoch: Long,
        meal: String?,
        origin: String = "search",
        photoId: String? = null,
    ): List<Entry> {
        val array = JSONArray()
        lines.forEach { array.put(it.toWire()) }
        val args = JSONObject().put("items", array).put("at", atEpoch).put("origin", origin)
        if (meal != null) args.put("meal", meal)
        photoId?.takeIf { it.isNotBlank() }?.let { args.put("photoId", it) }
        return entries(checkNotNull(writingMeals(args) { call("food.logCart", args) }) { "The meal could not be saved." }).also {
            if (it.isNotEmpty()) noteFoodMutated()
            check(it.size == lines.size) { "Some food entries could not be saved." }
        }
    }

    @Synchronized
    fun quick(
        name: String,
        kcal: Double,
        protein: Double?,
        carbs: Double?,
        fat: Double?,
        atEpoch: Long,
        meal: String?,
        origin: String = "quick",
        photoId: String? = null,
    ): List<Entry> {
        val args = JSONObject().put("name", name).put("kcal", kcal).put("at", atEpoch).put("origin", origin)
        protein?.let { args.put("proteinG", it) }; carbs?.let { args.put("carbsG", it) }; fat?.let { args.put("fatG", it) }
        meal?.let { args.put("meal", it) }
        photoId?.takeIf { it.isNotBlank() }?.let { args.put("photoId", it) }
        return entries(checkNotNull(writingMeals(args) { call("food.quick", args) }) { "Could not save the meal." }).also {
            check(it.size == 1) { "Could not save the meal." }
            noteFoodMutated()
        }
    }

    /** The edited entry and the one it replaced, so the Health Connect record can be swapped. */
    data class Edit(val updated: Entry, val previous: Entry, val updatedVersion: String, val previousVersion: String)
    data class Reversal(val restored: Entry, val replaced: Entry, val changed: Boolean)

    @Synchronized
    fun edit(id: String, grams: Double?, atEpoch: Long?, meal: String?, changeMeal: Boolean): Edit? {
        val args = JSONObject().put("id", id)
        grams?.let { args.put("grams", it) }; atEpoch?.let { args.put("at", it) }
        if (changeMeal) args.put("meal", meal ?: JSONObject.NULL)
        val json = writingMeals(args) { call("food.edit", args) } ?: return null
        noteFoodMutated()
        return Edit(entry(json.getJSONObject("entry")), entry(json.getJSONObject("previous")),
            JSONObject().put("version", json.getString("updatedVersion")).toString(), json.getString("previousVersion"))
    }

    @Synchronized
    internal fun versionAfterMirror(edit: Edit): Edit {
        val args = JSONObject().put("ids", JSONArray(listOf(edit.updated.id)))
        val row = call("food.snapshot", args)?.optJSONArray("entries")?.optJSONObject(0) ?: return edit
        val expected = JSONObject(edit.updatedVersion).put("healthId", row.opt("healthId") ?: JSONObject.NULL)
        return edit.copy(updatedVersion = expected.toString())
    }

    internal class SupersededEdit : IllegalStateException("The meal has a newer change. It was kept.")

    @Synchronized
    fun revertEdit(expected: String, previous: String, recovering: Boolean): Reversal? {
        val args = JSONObject().put("previous", previous).put("recovering", recovering)
        val mirrored = JSONObject(expected)
        args.put("expected", mirrored.getString("version"))
        if (mirrored.has("healthId")) args.put("mirroredHealthId", mirrored.get("healthId"))
        val response = writingMeals(args) { callRaw("food.revertEdit", args) } ?: return null
        if (response.optString("error") == "conflict") {
            noteFoodMutated()
            throw SupersededEdit()
        }
        if (response.has("error")) return null
        val changed = response.getBoolean("changed")
        if (changed) noteFoodMutated()
        return Reversal(entry(response.getJSONObject("restored")), entry(response.getJSONObject("replaced")), changed)
    }

    @Synchronized
    fun snapshotEntries(ids: List<String>): String = checkNotNull(
        call("food.snapshot", JSONObject().put("ids", JSONArray(ids))),
    ) { "Could not read the saved food." }.getJSONArray("entries").toString()

    @Synchronized
    fun restoreEntries(snapshot: String): List<Entry> {
        val rows = JSONArray(snapshot)
        val args = JSONObject().put("entries", rows)
        val result = checkNotNull(writingMeals(args) { call("food.restore", args) }) { "The original food could not be restored." }
        return entries(result).also { restored ->
            check(restored.size == rows.length()) { "Some food entries are still missing." }
            if (result.getInt("inserted") > 0) noteFoodMutated()
        }
    }

    /**
     * What [delete] took away. [removal] is the core's, with its sentence and its Undo; it is null when the journal is shut,
     * and where the core is not asked about doses ([withDoses] false: [journal] answered null).
     */
    data class Removed(val entries: List<Entry>, val removal: CoreBiohack.MealRemoval?, val withDoses: Boolean)

    @Synchronized
    fun delete(ids: List<String>): Removed {
        val args = JSONObject().put("ids", JSONArray(ids))
        val mine = journal?.invoke()
        val json = checkNotNull(writingMeals(args, mine) { call("food.delete", args) }) { "The meal could not be removed." }
        val removal = json.optJSONObject("removal")?.let {
            CoreBiohack.wire.decodeFromString(CoreBiohack.MealRemoval.serializer(), it.toString())
        }
        val removed = entries(json, "removed")
        if (removed.isNotEmpty()) noteFoodMutated()
        return Removed(removed, removal, withDoses = mine != null)
    }

    /** What [takeBack] answered. */
    sealed interface TakenBack {
        /** [settled] is false when the meals went and their doses could not yet: the next read finishes it. */
        data class Done(val removed: List<Entry>, val settled: Boolean = true) : TakenBack
        /** Nothing of the save is there. */
        data object NotFound : TakenBack
        /** A dose of theirs was changed, deleted or given a note since. Nothing went. */
        data class ChangedSince(val name: String, val atMs: Long) : TakenBack
    }

    /**
     * The Undo of one save (`food.takeBack`), whole or not at all: the meals [ids], the doses they gave and the [doses] typed
     * with them. Either list can be empty. It is no removal, so nothing offers them again, also after a stop.
     */
    @Synchronized
    fun takeBack(ids: List<String>, doses: List<String>): TakenBack {
        val args = JSONObject().put("ids", JSONArray(ids)).put("doses", JSONArray(doses))
        val json = checkNotNull(writingMeals(args) { call("food.takeBack", args) }) { "It could not be taken back." }
        return when (val answer = json.getString("answer")) {
            "done" -> {
                noteFoodMutated()
                TakenBack.Done(entries(json, "removed"), json.getBoolean("dosesSettled"))
            }
            "notFound" -> TakenBack.NotFound
            "changedSince" -> TakenBack.ChangedSince(json.getString("name"), json.getLong("atMs"))
            else -> error("food.takeBack: unknown answer $answer")
        }
    }

    @Synchronized
    fun copy(ids: List<String>, days: List<String>): List<Entry> {
        val args = JSONObject().put("ids", JSONArray(ids)).put("days", JSONArray(days))
        return entries(writingMeals(args) { call("food.copy", args) }).also { if (it.isNotEmpty()) noteFoodMutated() }
    }

    @Synchronized
    fun setHealthId(id: String, healthId: String?) {
        call("food.setHealthId", JSONObject().put("id", id).put("healthId", healthId ?: JSONObject.NULL))
    }

    fun saveOwn(item: Item, origin: String): Item? =
        call("food.saveOwn", JSONObject().put("item", item.json).put("origin", origin))?.let(::item)

    fun deleteOwn(id: String): Boolean =
        call("food.deleteOwn", JSONObject().put("id", id))?.optBoolean("ok") == true

    fun makeRecipe(name: String, ids: List<String>, servings: Double, recipeId: String? = null): Item? =
        call("food.makeRecipe", JSONObject().put("name", name).put("ids", JSONArray(ids)).put("servings", servings).put("recipeId", recipeId))?.let(::item)

    fun deleteRecipe(id: String): Boolean =
        call("food.deleteRecipe", JSONObject().put("id", id))?.optBoolean("ok") == true

    fun parseLabel(lines: List<String>): Label? {
        val json = call("food.parseLabel", JSONObject().put("lines", JSONArray(lines))) ?: return null
        return Label(numbers(json.optJSONObject("per100")), json.number("servingAmount"), json.optBoolean("complete"))
    }

    fun packs(): List<Pack> {
        val array = call("food.packs")?.optJSONArray("packs") ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val p = array.optJSONObject(index) ?: return@mapNotNull null
            Pack(p.optString("country"), p.optString("iso"), p.optInt("rows"), p.optString("builtAt"), p.optString("sha256"))
        }
    }

    /** Null on success, else the core's failure name (`checksumMismatch`, `notEnoughSpace`, ...). */
    fun installPack(path: String, sha256: String): String? {
        if (!CoreRuntime.available) return "unavailable"
        val text = CoreRuntime.call("food.installPack", JSONObject().put("path", path).put("sha256", sha256).toString()) ?: return "unavailable"
        return runCatching { JSONObject(text).optString("error").ifEmpty { null } }.getOrDefault("invalidArchive")
    }

    data class NutrientRow(val nutrient: String, val average: Double?, val today: Double, val reference: Double?,
                           val atMost: Boolean, val source: String?, val coverage: Double, val estimatedShare: Double,
                           val modelShare: Double, val status: String,
                           val topFoods: List<Pair<String, Double>>)
    data class NutrientReport(val loggedDays: Int, val rows: List<NutrientRow>) {
        val fine get() = rows.count { it.status == "fine" }
        val judged get() = rows.count { it.status == "fine" || it.status == "attention" }
    }

    /** Seven days against the EFSA references for this person (`FoodNutrientReport` in the core). */
    data class Goals(val kcal: Double, val basis: String, val burnKcal: Double, val planDeltaKcal: Double,
                     val proteinG: Double?, val carbsG: Double?, val fatG: Double?)

    /** The calorie goal (the plan's or the wearer's fixed one) and its macro split (`FoodTargets` in the core). */
    fun goals(measured: Double?, allDays: Double?, formula: Double?, delta: Double?, fixedKcal: Double?,
              protein: Double?, carbs: Double?, fat: Double?): Goals? {
        val args = JSONObject()
        listOf("measuredMeanKcal" to measured, "allDaysMeanKcal" to allDays, "formulaTdeeKcal" to formula, "dailyDeltaKcal" to delta,
               "fixedKcal" to fixedKcal, "proteinPercent" to protein, "carbsPercent" to carbs, "fatPercent" to fat)
            .forEach { (k, v) -> v?.let { args.put(k, it) } }
        val json = call("food.goals", args) ?: return null
        val c = json.optJSONObject("calories") ?: return null
        val m = json.optJSONObject("macros")
        return Goals(c.optDouble("kcal"), c.optString("basis"), c.optDouble("burnKcal"), c.optDouble("planDeltaKcal"),
                     m?.optDouble("proteinG"), m?.optDouble("carbsG"), m?.optDouble("fatG"))
    }

    fun nutrients(day: String, sex: String, age: Int?, weightKg: Double?, heightCm: Double?, energyKcal: Double?,
                  span: String = "week"): NutrientReport? {
        val args = JSONObject().put("day", day).put("sex", sex).put("span", span)
        age?.let { args.put("age", it) }
        weightKg?.let { args.put("weightKg", it) }; heightCm?.let { args.put("heightCm", it) }; energyKcal?.let { args.put("energyKcal", it) }
        val json = call("food.nutrients", args) ?: return null
        val rows = json.optJSONArray("rows") ?: return null
        return NutrientReport(json.optInt("loggedDays"), (0 until rows.length()).mapNotNull { i ->
            val r = rows.optJSONObject(i) ?: return@mapNotNull null
            val ref = r.optJSONObject("reference")
            val top = r.optJSONArray("topFoods") ?: JSONArray()
            NutrientRow(r.optString("nutrient"), r.optDouble("average"), r.optDouble("today"),
                ref?.optDouble("amount"), ref?.optString("kind") == "atMost", ref?.optString("source"),
                r.optDouble("coverage"), r.optDouble("estimatedShare", 0.0), r.optDouble("modelShare", 0.0), r.optString("status"),
                perLoggedDay((0 until top.length()).mapNotNull { j -> top.optJSONObject(j)?.let { it.optString("name") to it.optDouble("amount") } },
                             json.optInt("loggedDays")))
        })
    }

    /** The core's top foods carry window totals while the row's average is per logged day; put both on the per-day scale. */
    internal fun perLoggedDay(foods: List<Pair<String, Double>>, loggedDays: Int): List<Pair<String, Double>> {
        val days = loggedDays.coerceAtLeast(1)
        return foods.map { (name, total) -> name to total / days }
    }

    fun removePack(country: String) { call("food.removePack", JSONObject().put("country", country)) }

    /** Open Food Facts online (only in the online mode); null when the network failed. */
    fun onlineSearch(query: String, countries: List<String>, language: String): List<Item>? {
        val json = callRaw("food.onlineSearch", JSONObject().put("query", query).put("countries", JSONArray(countries)).put("language", language))
            ?: return null
        if (json.has("error")) return null
        return items(json)
    }

    fun onlineBarcode(code: String, language: String): Item? =
        call("food.onlineBarcode", JSONObject().put("code", code).put("language", language))?.let(::item)

    /** The cart's products with missing nutrients borrowed from the closest BLS food; unchanged ones as they were. */
    fun coachEnrich(items: List<Item>): List<Item>? {
        val array = JSONArray(); items.forEach { array.put(it.json) }
        val json = call("coach.foodEnrich", JSONObject().put("items", array)) ?: return null
        return items(json).takeIf { it.size == items.size }
    }

    fun coachReadsPhotos(): Boolean = call("coach.foodPhotos")?.optBoolean("reads") == true

    /** A described or photographed meal as cart lines and the foods the coach named but the phone did not find. */
    fun coachCart(description: String, imageBase64: String?): Pair<List<CartLine>, List<String>>? {
        val args = JSONObject().put("description", description)
        imageBase64?.let { args.put("image", it).put("mimeType", "image/jpeg") }
        val json = call("coach.foodCart", args) ?: return null
        val lines = json.optJSONArray("lines") ?: JSONArray()
        val unmatched = json.optJSONArray("unmatched") ?: JSONArray()
        return (0 until lines.length()).mapNotNull { index ->
            val line = lines.optJSONObject(index) ?: return@mapNotNull null
            CartLine(item(line.getJSONObject("item")), line.optDouble("grams"))
        } to (0 until unmatched.length()).mapNotNull { unmatched.optJSONObject(it)?.optString("name") }
    }

    private fun callRaw(op: String, args: JSONObject): JSONObject? {
        if (!CoreRuntime.available) return null
        val text = CoreRuntime.call(op, args.toString()) ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    /** A food item from an online result (Open Food Facts JSON already converted by Kotlin into the shared shape). */
    fun itemJson(id: String, source: String, name: String, brand: String?, servingG: Double?, servingLabel: String?,
                 per100g: Map<String, Double>, barcode: String?): Item {
        val json = JSONObject().put("id", id).put("source", source).put("name", name).put("per100g", JSONObject(per100g))
        brand?.let { json.put("brand", it) }; servingG?.let { json.put("servingG", it) }
        servingLabel?.let { json.put("servingLabel", it) }; barcode?.let { json.put("barcode", it) }
        return item(json)
    }

    /** The week strip's seven days and, when [withScore], the week's nutrition score (null below five logged days). */
    fun week(day: String, today: String, withScore: Boolean, sex: String): Week? {
        val json = call("food.week", JSONObject().put("day", day).put("today", today).put("score", withScore).put("sex", sex)) ?: return null
        val days = json.optJSONArray("days") ?: JSONArray()
        val score = json.optJSONObject("score")?.let { s ->
            val parts = s.optJSONArray("parts") ?: JSONArray()
            Score(s.optDouble("score"), (0 until parts.length()).mapNotNull { i ->
                parts.optJSONObject(i)?.let { ScorePart(it.optString("component"), it.optDouble("points"), it.optDouble("amountPerDay")) }
            }, s.optInt("loggedDays"), s.number("processedShare"))
        }
        return Week((0 until days.length()).mapNotNull { i ->
            days.optJSONObject(i)?.let { WeekDay(it.optString("day"), numbers(it.optJSONObject("totals"))) }
        }, json.optInt("loggedDays"), score)
    }

    /** "As usual": a meal eaten on several of the last days, offered at its time of day; null without one. */
    fun habit(day: String, nowEpoch: Long): Habit? {
        val json = call("food.habit", JSONObject().put("day", day).put("now", nowEpoch)) ?: return null
        return Habit(json.optString("kind"), json.optInt("days"), entries(json), json.text("motif"))
    }

    /** The evening sentence's observations for [day], read against the same goals as the plate and the card. */
    fun sentence(day: String, proteinGoalG: Double?, sex: String, age: Int?, weightKg: Double?, heightCm: Double?, energyKcal: Double?): List<SentencePoint> {
        val args = JSONObject().put("day", day).put("sex", sex)
        age?.let { args.put("age", it) }
        proteinGoalG?.let { args.put("proteinGoalG", it) }; weightKg?.let { args.put("weightKg", it) }
        heightCm?.let { args.put("heightCm", it) }; energyKcal?.let { args.put("energyKcal", it) }
        val array = call("food.sentence", args)?.optJSONArray("points") ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.let { SentencePoint(it.optString("nutrient"), it.optBoolean("plenty"), it.optBoolean("watch")) }
        }
    }
}
