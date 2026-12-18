package com.nutrition.healthsync.daily

import kotlin.math.abs
import kotlin.math.roundToInt

internal fun widgetSummary(state: DiaryState, date: String): Pair<String, String> {
    if (!state.signedIn) return "Sign in to Nutrition" to "Open Settings"
    val day = state.snapshot.days.firstOrNull { it.date == date }
        ?: return "Open today’s diary" to "No saved totals for today"
    fun total(nutrient: (Food) -> Double) = day.entries.sumOf { nutrient(it.food) * it.quantity }.roundToInt()
    val kcal = total(Food::kcal)
    val balance = day.goal?.takeIf { it > 0 }?.let {
        val left = it.roundToInt() - kcal
        if (left < 0) " · ${abs(left)} over" else " · $left left"
    }.orEmpty()
    return "$kcal kcal$balance" to "P ${total(Food::protein)} g   C ${total(Food::carbs)} g   F ${total(Food::fat)} g"
}

internal fun parseMeasure(date: String, weight: String, fat: String): Measure? {
    fun amount(text: String): Double? {
        val raw = text.trim().replace(',', '.')
        if (!Regex("[0-9]{1,9}([.][0-9])?").matches(raw)) return null
        return raw.toDoubleOrNull()
    }
    val kg = amount(weight)?.takeIf { it > 0 } ?: return null
    val percentage = if (fat.isBlank()) null else amount(fat)?.takeIf { it > 0 && it < 100 } ?: return null
    return Measure(date, kg, percentage)
}
