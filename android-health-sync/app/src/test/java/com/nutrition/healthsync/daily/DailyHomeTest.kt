package com.nutrition.healthsync.daily

import org.junit.Assert.assertEquals
import org.junit.Test

class DailyHomeTest {
    @Test
    fun `day totals count servings across meals without subtracting exercise`() {
        val oats = Food(name = "Oats", kcal = 120.0, protein = 3.0, carbs = 24.0, fat = 1.5)
        val day = Day(goal = 220.0, exercise = 50.0, entries = listOf(
            Entry(meal = "breakfast", food = oats, quantity = 1.5),
            Entry(meal = "snack", food = oats, quantity = 0.5),
        ))
        assertEquals(HomeTotals(240.0, 6.0, 48.0, 3.0), day.entries.homeTotals())
    }
}
