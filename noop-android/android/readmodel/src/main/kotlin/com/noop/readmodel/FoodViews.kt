package com.noop.readmodel

/**
 * Pure-JVM immutable `:readmodel` projections for food items, logged entries, meals, habits,
 * search combo suggestions, and versioned meal edit recovery (`DC-COREDB-2393..2397`,
 * `DC-COREDB-2399..2400`, `DC-COREDB-2652..2653`).
 *
 * Module invariant: zero `org.json`, Android SDK, `:data`, or `:core-bridge` imports.
 */
public data class CoreFoodItemView(
    val id: String,
    val source: String,
    val name: String,
    val brand: String?,
    val servingG: Double?,
    val servingLabel: String?,
    val per100g: Map<String, Double>,
    val barcode: String?,
    val estimatedFrom: String? = null,
    val estimatedCount: Int = 0,
    val nameEn: String? = null,
    val portionTotals: Map<String, Double>? = null,
) {
    public val captureKcal: Double? get() = (portionTotals ?: per100g)["energy_kcal"]
    public val defaultGrams: Double? get() = if (portionTotals == null) servingG ?: 100.0 else null

    /** A first measurement describes one portion. Only weighed foods already have a density. */
    public fun scaled(grams: Double?): Map<String, Double> {
        portionTotals?.let { return it }
        if (grams == null) return emptyMap()
        if (!grams.isFinite() || grams <= 0.0) {
            return per100g.mapValues { 0.0 }
        }
        return per100g.mapValues { (_, per100) ->
            if (per100.isFinite()) per100 * grams / 100.0 else 0.0
        }
    }
}

public data class CoreFoodEntryView(
    val id: String,
    val loggedAt: Long,
    val day: String,
    val meal: String?,
    val foodId: String?,
    val name: String,
    val brand: String?,
    val grams: Double?,
    val portionLabel: String?,
    val totals: Map<String, Double>,
    val per100g: Map<String, Double>?,
    val origin: String,
    val healthId: String?,
)

public data class CoreFoodMealView(
    val kind: String,
    val start: Long,
    val entries: List<CoreFoodEntryView>,
    val totals: Map<String, Double>,
    val motif: String? = null,
)

public data class CoreFoodHabitView(
    val kind: String,
    val days: Int,
    val entries: List<CoreFoodEntryView>,
    val motif: String? = null,
)

public data class CoreFoodComboPartView(
    val query: String,
    val item: CoreFoodItemView,
    val suggestedGrams: Double,
    val portionLabel: String? = null,
)

public data class CoreFoodComboSuggestionView(
    val label: String,
    val parts: List<CoreFoodComboPartView>,
)

public data class JournalFoodEditView(
    val updated: CoreFoodEntryView,
    val previous: CoreFoodEntryView,
    val updatedVersion: String,
    val previousVersion: String,
)

public class JournalFoodSupersededEditView(
    message: String = "The meal has a newer change. It was kept.",
) : IllegalStateException(message)

/** Keeps the resolved, immutable portions alongside their IDs through the List<String> capture contract. */
public class RankedFoodIds(rows: List<Pair<String, CoreFoodItemView?>>) : AbstractList<String>() {
    private val entries = rows.toList()
    override val size: Int get() = entries.size
    override fun get(index: Int): String = entries[index].first
    public fun itemAt(index: Int): CoreFoodItemView? = entries.getOrNull(index)?.second
}
