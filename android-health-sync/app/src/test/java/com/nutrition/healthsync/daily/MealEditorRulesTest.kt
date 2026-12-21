package com.nutrition.healthsync.daily

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MealEditorRulesTest {
    @Test
    fun `servings accept decimal fractions without converting invalid or missing values to one`() {
        assertEquals(0.5, servingCount(".5"))
        assertEquals(1.5, servingCount("1,5"))
        for (bad in listOf("", "0", "-1", "NaN", "Infinity", "1e3", "1.2.3")) {
            assertNull(bad, servingCount(bad))
        }
    }

    @Test
    fun `explicit meal wins over local clock suggestion`() {
        assertEquals("lunch", suggestedMeal("lunch", 8))
        assertEquals("breakfast", suggestedMeal(null, 8))
        assertEquals("lunch", suggestedMeal(null, 13))
        assertEquals("snack", suggestedMeal(null, 16))
        assertEquals("dinner", suggestedMeal(null, 19))
    }

    @Test
    fun `picker ranks favourites and recents using the latest quantity for the exact serving`() {
        val oats = Food("1", "Oats", "40 g")
        val small = Food("2", "Oats", "20 g")
        val bowl = Food("3", "Oat bowl", recipe = true)
        val history = listOf(
            Day("2026-02-01", entries = listOf(Entry(food = oats, quantity = 0.5))),
            Day("2026-02-03", entries = listOf(Entry(food = bowl), Entry(food = oats, quantity = 1.2))),
            Day("2026-02-02", entries = listOf(Entry(food = oats, quantity = 3.0))),
        )
        val picker = MealPicker(DiaryState(Snapshot("u", listOf(small, oats, bowl), history), setOf("3")))
        assertEquals(1.2, picker.quantity(oats), 0.0)
        assertEquals(1.0, picker.quantity(small), 0.0)
        assertEquals(listOf(bowl, oats, small), picker.find(FoodList.ALL, ""))
        assertEquals(listOf(oats, bowl), picker.find(FoodList.RECENT, ""))
        assertEquals(listOf(bowl), picker.find(FoodList.RECIPES, "OAT"))
        assertEquals(listOf(bowl), picker.find(FoodList.FAVOURITES, ""))
        assertEquals(listOf(small), picker.find(FoodList.ALL, "20 g"))
    }

    @Test
    fun `validate storage precision before queuing while offline`() {
        assertNull(servingCount("0.05"))
        assertNull(servingCount("1000000000"))
        assertNull(mealNumber("100000000"))
        assertNull(mealNumber("1.234"))
        assertEquals(1.5, servingCount("1.50"))
        assertEquals(1.25, mealNumber("1.25"))
        assertEquals(0.0, mealNumber("0"))
    }
}
