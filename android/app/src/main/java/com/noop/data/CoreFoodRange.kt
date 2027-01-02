package com.noop.data

import com.noop.core.CoreFood
import com.noop.core.CoreReadCache
import com.noop.core.CoreRuntime
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class FoodMealDay(val day: LocalDate, val meals: List<Meal>) {
    data class Meal(val kind: String, val start: Long)
}

/** Logged meal times in an inclusive day range, for alignment with sleep and other time series. */
internal suspend fun CoreFood.daysInRange(startDay: LocalDate, endDay: LocalDate): List<FoodMealDay>? {
    if (startDay > endDay) return emptyList()
    val key = CoreReadCache.key("food.daysInRange", "$startDay:$endDay:$writeRevision")
    return CoreReadCache.shared.getOrComputeSuspend(key, estimateBytes = { days ->
        days.sumOf { 64L + it.meals.size * 64L }
    }) {
        withContext(Dispatchers.IO) {
            if (!CoreRuntime.available) return@withContext null
            val args = JSONObject().put("startDay", startDay.toString()).put("endDay", endDay.toString())
            val answer = CoreRuntime.call("food.daysInRange", args.toString()) ?: return@withContext null
            parseFoodMealDays(answer)
        }
    }
}

internal fun parseFoodMealDays(answer: String): List<FoodMealDay>? = runCatching {
    val days = JSONObject(answer).getJSONArray("days")
    List(days.length()) { index ->
        val day = days.getJSONObject(index)
        val meals = day.getJSONArray("meals")
        FoodMealDay(LocalDate.parse(day.getString("day")), List(meals.length()) { mealIndex ->
            val meal = meals.getJSONObject(mealIndex)
            FoodMealDay.Meal(meal.getString("kind"), meal.getLong("start"))
        })
    }
}.getOrNull()
