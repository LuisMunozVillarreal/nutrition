package com.nutrition.healthsync.daily

import android.content.Context
import android.widget.Toast
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/** Nutrient amounts are per displayed serving, not per pack. */
@Serializable
data class Food(
    val id: String = "",
    val name: String = "",
    val serving: String = "1 serving",
    val kcal: Double = 0.0,
    val protein: Double = 0.0,
    val carbs: Double = 0.0,
    val fat: Double = 0.0,
    val barcode: String = "",
    val recipe: Boolean = false,
)

@Serializable
data class Entry(
    val id: String = "",
    val revision: String = "",
    val date: String = "",
    val meal: String = "",
    val food: Food = Food(),
    val quantity: Double = 1.0,
    val sourceId: String = "",
    val sourceRevision: String = "",
)

@Serializable
data class Day(
    val date: String = "",
    val goal: Double? = null,
    val proteinGoal: Double? = null,
    val carbsGoal: Double? = null,
    val fatGoal: Double? = null,
    val steps: Int? = null,
    val exercise: Double? = null,
    val entries: List<Entry> = emptyList(),
)

@Serializable
data class Measure(
    val date: String = "",
    val weight: Double = 0.0,
    val bodyFat: Double? = null,
    val observedAt: String = "",
    val submissionId: String = "",
)

@Serializable
data class Snapshot(
    val account: String = "",
    val foods: List<Food> = emptyList(),
    val days: List<Day> = emptyList(),
    val measurements: List<Measure> = emptyList(),
)

@Serializable
data class DiaryState(
    val snapshot: Snapshot = Snapshot(),
    val favourites: Set<String> = emptySet(),
    val pending: Int = 0,
    val problems: List<String> = emptyList(),
    val signedIn: Boolean = false,
    val origin: String = "",
)

internal val DiaryState.ownerKey: String
    get() = if (signedIn) "$origin|${snapshot.account}" else ""

@Serializable
data class LabelDraft(
    val name: String = "",
    val barcode: String = "",
    val serving: String = "",
    val kcal: Double? = null,
    val protein: Double? = null,
    val carbs: Double? = null,
    val fat: Double? = null,
)

interface DiaryStore {
    val state: StateFlow<DiaryState>
    suspend fun refresh(date: String)
    suspend fun save(entries: List<Entry>)
    suspend fun delete(entry: Entry)
    suspend fun changeWithUndo(before: Entry, after: Entry?): String = error("Undo unavailable")
    suspend fun undo(token: String): Unit = error("Undo unavailable")
    suspend fun measure(value: Measure)
    suspend fun favourite(food: Food)
    suspend fun lookup(barcode: String): Food?
    suspend fun discardConflict(index: Int)
    suspend fun disconnect()
}

fun dailyMessage(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
