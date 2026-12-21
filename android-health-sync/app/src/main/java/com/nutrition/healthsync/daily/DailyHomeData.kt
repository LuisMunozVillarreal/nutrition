package com.nutrition.healthsync.daily

internal data class HomeTotals(val kcal: Double, val protein: Double, val carbs: Double, val fat: Double)

internal fun List<Entry>.homeTotals() = HomeTotals(
    sumOf { it.food.kcal * it.quantity },
    sumOf { it.food.protein * it.quantity },
    sumOf { it.food.carbs * it.quantity },
    sumOf { it.food.fat * it.quantity },
)
