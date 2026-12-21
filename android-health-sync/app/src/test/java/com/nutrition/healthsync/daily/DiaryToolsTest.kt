package com.nutrition.healthsync.daily

import org.junit.Assert.*
import org.junit.Test

class DiaryToolsTest {
    @Test fun summaryIncludesFractionalServingsAndNeverShowsYesterdayAsToday() {
        val day = Day(date = "2026-12-18", goal = 300.0, entries = listOf(
            Entry(food = Food(kcal = 240.0, protein = 16.0, carbs = 10.0, fat = 14.0), quantity = 1.5),
        ))
        val state = DiaryState(Snapshot(days = listOf(day)), signedIn = true)
        assertEquals("360 kcal · 60 over", widgetSummary(state, day.date).first)
        assertEquals("P 24 g   C 15 g   F 21 g", widgetSummary(state, day.date).second)
        assertEquals("Open today’s diary", widgetSummary(state, "2026-12-19").first)
        assertEquals("Sign in to Nutrition", widgetSummary(state.copy(signedIn = false), day.date).first)
    }

    @Test fun measurementKeepsMissingFatDistinctFromZeroAndMatchesStoredPrecision() {
        assertEquals(Measure("2026-12-18", 73.2, null), parseMeasure("2026-12-18", "73,2", ""))
        assertEquals(Measure("2026-12-18", 73.2, 14.3), parseMeasure("2026-12-18", "73.2", "14.3"))
        for (w in listOf("", "0", "-3", "NaN", "70.29", "Infinity")) assertNull(parseMeasure("2026-12-18", w, ""))
        for (f in listOf("oops", "-1", "0", "100", "101", "12.34")) assertNull(parseMeasure("2026-12-18", "70", f))
    }
}
