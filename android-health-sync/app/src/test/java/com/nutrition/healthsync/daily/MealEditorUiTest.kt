package com.nutrition.healthsync.daily

import android.app.Dialog
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.descendants
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MealEditorUiTest {
    private val day = "2026-10-31"
    private val oats = Food("o", "Oats", "40 g", 140.0)
    private val entry = Entry("a", "v1", day, "breakfast", oats, 1.5)
    private val store = EditorStore(Snapshot("u", listOf(oats), listOf(Day(day, entries = listOf(entry)))))
    private val host = Robolectric.buildActivity(AppCompatActivity::class.java)
    private lateinit var editor: MealEditor
    private val dates = mutableListOf<String>()
    private val dialog: Dialog get() = requireNotNull(ShadowDialog.getLatestDialog())
    private val controls get() = (dialog.window!!.decorView as ViewGroup).descendants.filterIsInstance<TextView>()
    private fun field(hint: String) = controls.filterIsInstance<TextInputEditText>().first { it.hint == hint }
    private fun tap(label: String) {
        controls.first { it.text.toString() == label && it.isClickable && it.visibility == View.VISIBLE }.performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Before fun start() {
        host.create()
        editor = MealEditor(host.get(), store) { dates.add(it) }
        host.start().resume().visible()
    }

    @After fun close() {
        host.pause().stop().destroy()
    }

    @Test fun `quick log honours meal and last serving without modifying previous entry`() {
        editor.open(day, "dinner")
        tap("Recent")
        tap("Oats")
        assertEquals("1.5", field("Servings").text.toString())
        tap("Log food")
        assertEquals(listOf(entry.copy(id = "", revision = "", meal = "dinner")), store.saved.single())
        assertEquals(listOf(day), dates)
    }

    @Test fun `failed edit keeps inputs and retries against original revision`() {
        editor.edit(entry)
        field("Servings").setText("2.2")
        tap("Snack")
        store.error = "Try again"
        tap("Save changes")
        assertTrue(dialog.isShowing)
        assertTrue(store.saved.isEmpty())
        store.error = null
        tap("Save changes")
        assertEquals(entry.copy(meal = "snack", quantity = 2.2), store.saved.single().single())
    }

    @Test fun `delete sends the original revision and undo restores as new`() {
        editor.edit(entry)
        tap("Delete")
        assertEquals(listOf(entry), store.deleted)
        val root = host.get().window.decorView as ViewGroup
        root.descendants.filterIsInstance<TextView>().first { it.text == "Undo" }.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(entry.copy(id = "", revision = ""), store.saved.single().single())
    }

    @Test fun `copy keeps duplicate servings and submits one batch of new entries`() {
        val second = entry.copy(id = "b", quantity = 3.0)
        val source = Day(day, entries = listOf(entry, second, entry.copy(id = "c", meal = "snack")))
        store.state.value = store.state.value.copy(snapshot = store.state.value.snapshot.copy(days = listOf(source)))
        editor.copy("2026-11-01", "breakfast")
        field("Servings").setText("0.7")
        tap("Lunch")
        tap("Copy meal")
        val target = "2026-11-01"
        assertEquals(listOf(0.7, 3.0).map { Entry(date = target, meal = "lunch", food = oats, quantity = it) },
            store.saved.single())
        assertEquals(listOf(target), dates)
    }

    @Test fun `OCR blanks require a correction but an explicit zero survives review`() {
        editor.review(day, "lunch", LabelDraft("Rice", "00123457", "100 g", 113.0, 3.0, null, 0.0))
        assertEquals("", field("Carbs (g)").text.toString())
        assertEquals("0", field("Fat (g)").text.toString())
        tap("Create and log")
        assertTrue(store.saved.isEmpty())
        field("Carbs (g)").setText("25")
        field("Food name").setText("Brown rice")
        tap("Create and log")
        assertEquals(Food("", "Brown rice", "100 g", 113.0, 3.0, 25.0, 0.0, "00123457"),
            store.saved.single().single().food)
    }

    @Test fun `existing barcode goes directly to quantity and never creates a new food`() {
        store.result.complete(oats)
        editor.lookup(day, "breakfast", "00123457")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("00123457"), store.codes)
        tap("Log food")
        assertEquals(oats, store.saved.single().single().food)
    }

    @Test fun `cancelling lookup ignores a late match`() {
        editor.lookup(day, "lunch", "00123457")
        val progress = dialog
        progress.cancel()
        store.result.complete(oats)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
        assertTrue(store.saved.isEmpty())
    }

    @Test fun `a different account cannot save the open form`() {
        editor.pick(day, oats)
        store.state.value = DiaryState(snapshot = Snapshot(account = "other"), signedIn = true)
        tap("Log food")
        assertTrue(store.saved.isEmpty())
    }

    @Test fun `copy from another date is available even when yesterday is empty`() {
        editor.open("2026-11-04", "breakfast")
        tap("Copy meal")
        val form = dialog
        tap("From Tue, 3 Nov 2026 · Breakfast")
        val calendar = dialog as android.app.DatePickerDialog
        calendar.updateDate(2026, 9, 31)
        calendar.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        form.findViewById<View>(android.R.id.button1).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(entry.copy(id = "", revision = "", date = "2026-11-04"), store.saved.single().single())
    }

    @Test fun `missing barcode lookup allows manual entry offline with the original code`() {
        store.result.completeExceptionally(IllegalStateException("Offline"))
        editor.lookup(day, "snack", "00123457")
        shadowOf(Looper.getMainLooper()).idle()
        tap("Enter details")
        assertFalse(controls.any { it.text == "No match for this barcode" })
        field("Food name").setText("Carrots")
        field("Serving size").setText("75 g")
        field("Energy (kcal)").setText("28")
        field("Protein (g)").setText("0.5")
        field("Carbs (g)").setText("7")
        field("Fat (g)").setText("0")
        tap("Create and log")
        assertEquals(Entry(date = day, meal = "snack", food = Food("", "Carrots", "75 g", 28.0, 0.5,
            7.0, 0.0, "00123457")), store.saved.single().single())
    }

    @Test fun `favouriting an item does not log it`() {
        editor.pick(day, oats)
        tap("Add to favourites")
        assertEquals(setOf("o"), store.state.value.favourites)
        assertTrue(store.saved.isEmpty())
        assertTrue(controls.any { it.text == "Remove from favourites" })
    }

    @Test fun `unrecognised barcode starts blank rather than zero`() {
        store.result.complete(null)
        editor.lookup(day, "lunch", "00123457")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(field("Energy (kcal)").text.isNullOrEmpty())
        assertTrue(controls.any { it.text == "Read label photos" })
        assertTrue(store.saved.isEmpty())
    }

    @Test fun `an imported food stays editable until explicit save`() {
        store.result.complete(oats.copy(id = ""))
        editor.lookup(day, "dinner", "00123457")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(store.saved.isEmpty())
        field("Energy (kcal)").setText("155")
        tap("Create and log")
        assertEquals(oats.copy(id = "", kcal = 155.0, barcode = "00123457"), store.saved.single().single().food)
    }

    @Test fun `cancel stops outstanding copy source refresh`() {
        store.refreshGate = CompletableDeferred()
        editor.copy(day, "lunch")
        tap("Cancel")
        assertTrue(store.stoppedRefresh)
        assertTrue(store.saved.isEmpty())
    }

    @Test fun `cancel button releases a pending lookup`() {
        editor.lookup(day, "lunch", "00123457")
        tap("Cancel")
        assertTrue(store.stoppedLookup)
        assertTrue(store.saved.isEmpty())
    }

    @Test fun `manual food rejects oversized labels without submitting to offline queue`() {
        editor.open(day, "lunch")
        tap("New food")
        field("Food name").setText("o".repeat(256))
        field("Serving size").setText("40 g")
        for (label in listOf("Energy (kcal)", "Protein (g)", "Carbs (g)", "Fat (g)")) field(label).setText("1")
        tap("Create and log")
        assertTrue(store.saved.isEmpty())
        field("Food name").setText("Oats")
        tap("Create and log")
        assertEquals("Oats", store.saved.single().single().food.name)
    }
}

private class EditorStore(snapshot: Snapshot) : DiaryStore {
    override val state = MutableStateFlow(DiaryState(snapshot, signedIn = true))
    val saved = mutableListOf<List<Entry>>()
    val deleted = mutableListOf<Entry>()
    val codes = mutableListOf<String>()
    var result = CompletableDeferred<Food?>()
    var error: String? = null
    override suspend fun save(entries: List<Entry>) {
        error?.let { error(it) }
        saved.add(entries)
    }
    override suspend fun delete(entry: Entry) { deleted.add(entry) }
    var stoppedLookup = false
    override suspend fun lookup(barcode: String): Food? {
        codes.add(barcode)
        try {
            return result.await()
        } finally {
            stoppedLookup = true
        }
    }
    var refreshGate: CompletableDeferred<Unit>? = null
    var stoppedRefresh = false
    override suspend fun refresh(date: String) {
        try {
            refreshGate?.await()
        } finally {
            stoppedRefresh = true
        }
    }
    override suspend fun measure(value: Measure) = Unit
    override suspend fun favourite(food: Food) {
        state.value = state.value.copy(favourites = setOf(food.id))
    }
    override suspend fun discardConflict(index: Int) = Unit
    override suspend fun disconnect() = Unit
}
