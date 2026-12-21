package com.nutrition.healthsync.daily

private val decimal = Regex("[0-9]*[.,]?[0-9]*")

// Match the server DecimalFields before accepting an offline change. Never round a label silently.
private fun decimalValue(text: String, scale: Int): Double? {
    val value = text.trim().takeIf(decimal::matches)?.replace(',', '.')
        ?.toBigDecimalOrNull()?.stripTrailingZeros() ?: return null
    if (value.scale() > scale || value.precision() - value.scale() > 10 - scale) return null
    return value.toDouble()
}

internal fun mealNumber(text: String): Double? = decimalValue(text, scale = 2)

internal fun servingCount(text: String): Double? = decimalValue(text, scale = 1)?.takeIf { it > 0 }

internal val mealOptions = listOf("breakfast", "lunch", "snack", "dinner")

internal fun suggestedMeal(meal: String?, hour: Int): String = meal?.takeIf { it in mealOptions } ?: when (hour) {
    in 5..10 -> "breakfast"
    in 11..14 -> "lunch"
    in 18..21 -> "dinner"
    else -> "snack"
}

internal enum class FoodList { ALL, RECENT, FAVOURITES, RECIPES }

internal class MealPicker(state: DiaryState) {
    private val favourites = state.favourites
    private val latest = state.snapshot.days.sortedByDescending { it.date }
        .flatMap { it.entries.asReversed() }
        .filter { it.food.id.isNotBlank() }
        .distinctBy { it.food.id }
        .associateBy { it.food.id }
    private val foods = state.snapshot.foods.associateBy { it.id }
    private val recent = latest.keys.mapNotNull { foods[it] }
    private val all = (recent + foods.values).distinctBy { it.id }.sortedByDescending { it.id in favourites }

    fun quantity(food: Food): Double = latest[food.id]?.quantity ?: 1.0

    fun find(filter: FoodList, query: String): List<Food> {
        val candidates = when (filter) {
            FoodList.ALL -> all
            FoodList.RECENT -> recent
            FoodList.FAVOURITES -> all.filter { it.id in favourites }
            FoodList.RECIPES -> all.filter { it.recipe }
        }
        val term = query.trim()
        return if (term.isEmpty()) candidates else candidates.filter {
            it.name.contains(term, ignoreCase = true) || it.serving.contains(term, ignoreCase = true) ||
                it.barcode.contains(term)
        }
    }
}
