package com.noop.data

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CoreFoodRangeTest {
    @Test
    fun parsesDaysWithoutInventingMealsForMissingDays() {
        val json = """{"days":[{"day":"2026-12-02","meals":[{"kind":"dinner","start":1796230800}]},
            {"day":"2026-12-04","meals":[{"kind":"lunch","start":1796385600}]}]}"""
        val days = parseFoodMealDays(json).orEmpty()
        assertEquals(listOf(LocalDate.of(2026, 12, 2), LocalDate.of(2026, 12, 4)), days.map { it.day })
        assertEquals(listOf(FoodMealDay.Meal("dinner", 1796230800L)), days.first().meals)
        assertNull(parseFoodMealDays("""{"error":"unavailable"}"""))
    }
}
