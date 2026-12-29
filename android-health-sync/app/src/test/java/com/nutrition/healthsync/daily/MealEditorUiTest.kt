package com.nutrition.healthsync.daily

import android.app.Dialog
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.descendants
import com.google.android.material.textfield.TextInputEditText
import com.nutrition.healthsync.R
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
    class Host : AppCompatActivity() {
        lateinit var editor: MealEditor
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.AppTheme)
            super.onCreate(savedInstanceState)
            val capture = if (useNative) FoodCapture(this) {
                LabelPhoto(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888), "Farm House\nRolled Oats")
            } else FoodCapture(this, scanner = { CompletableDeferred<String?>().also(scans::add) }) { uri ->
                val text = if (uri.lastPathSegment == "front") "Oat Drink" else {
                    reading.await()
                    "Per 100 ml\nEnergy 42 kcal\nProtein 2 g\nFat 0 g"
                }
                LabelPhoto(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888), text)
            }
            editor = MealEditor(this, currentStore, capture) { dates.add(it) }
        }
        companion object {
            var useNative = false
            lateinit var currentStore: DiaryStore
            lateinit var reading: CompletableDeferred<Unit>
            val scans = mutableListOf<CompletableDeferred<String?>>()
            val dates = mutableListOf<String>()
        }
    }
    private val host = Robolectric.buildActivity(Host::class.java)
    private val editor get() = host.get().editor
    private val dates get() = Host.dates
    private val dialog: Dialog get() = requireNotNull(ShadowDialog.getLatestDialog())
    private val content get() = host.get().findViewById<ViewGroup>(android.R.id.content)
    private val picker get() = content.descendants.filterIsInstance<LogFoodPicker>().singleOrNull()
    private val controls get() = (picker ?: dialog.window!!.decorView as ViewGroup).descendants.filterIsInstance<TextView>()
    private fun field(hint: String) = controls.filterIsInstance<TextInputEditText>().first { it.hint == hint }
    private fun tap(label: String) {
        val screen = picker
        if (screen == null) {
            controls.first { it.text.toString() == label && it.isClickable && it.visibility == View.VISIBLE }.performClick()
        } else {
            val view = screen.descendants.first { it.isShown && (it.contentDescription == label ||
                it is TextView && it.text.toString() == label) }
            generateSequence(view) { it.parent as? View }.first { it.isClickable }.performClick()
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Before fun start() {
        Host.useNative = false
        dates.clear()
        Host.scans.clear()
        Host.currentStore = store
        Host.reading = CompletableDeferred()
        host.create().start().resume().visible()
    }

    @After fun close() {
        host.pause().stop().destroy()
    }

    @Test fun `native scan returns a package to the same meal after rotation and never auto logs`() {
        val food = oats.copy(name = "Farm House Rolled Oats")
        store.state.value = store.state.value.copy(snapshot = Snapshot("u", listOf(food)))
        Host.useNative = true
        host.recreate()
        editor.scan(day, "dinner")
        val launch = requireNotNull(shadowOf(host.get()).nextStartedActivityForResult)
        assertTrue(launch.intent.component!!.className.endsWith(".ScanFoodActivity"))
        host.recreate()
        host.get().activityResultRegistry.dispatchResult(launch.requestCode, android.app.Activity.RESULT_OK,
            android.content.Intent().putStringArrayListExtra("photos", arrayListOf("content://photos/oats")))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(store.codes.isEmpty())
        assertTrue(store.saved.isEmpty())
        tap("Farm House Rolled Oats · 40 g")
        tap("Log food")
        assertEquals("dinner", store.saved.single().single().meal)
    }

    @Test fun `recreating a review retains raw corrections and saves only on confirmation`() {
        editor.review(day, "breakfast", LabelDraft("Rice", "00123457", "100 g", 113.0, 3.0, null, 0.0))
        field("Food name").setText("Brown rice")
        field("Carbs (g)").setText("25.")
        field("Barcode").setText("96385074")
        field("Servings").setText("1.2")
        tap("Lunch")
        host.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(dialog.isShowing)
        assertEquals("25.", field("Carbs (g)").text.toString())
        assertTrue(store.saved.isEmpty())
        field("Carbs (g)").setText("25.5")
        tap("Create and log")
        assertEquals(Entry(date = day, meal = "lunch", quantity = 1.2,
            food = Food("", "Brown rice", "100 g", 113.0, 3.0, 25.5, 0.0, "96385074")), store.saved.single().single())
        host.recreate()
        assertFalse(dialog.isShowing)
    }

    @Test fun `recreating during a label save delivers its result once without offering a second submission`() {
        editor.review(day, "breakfast", LabelDraft("Rice", "00123457", "100 g", 113.0, 3.0, 25.0, 0.0))
        val gate = CompletableDeferred<Unit>()
        store.saveGate = gate
        tap("Create and log")
        host.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.findViewById<View>(android.R.id.button1).isEnabled)
        gate.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, store.saved.size)
        assertEquals(listOf(day), dates)
        assertFalse(dialog.isShowing)
    }

    @Test fun `switching servers dismisses a label review and does not restore it`() {
        editor.review(day, "breakfast", LabelDraft("Rice"))
        tap("Read label photos")
        val review = dialog
        store.state.value = store.state.value.copy(origin = "other")
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(review.isShowing)
        host.recreate()
        assertFalse(dialog.isShowing)
    }

    @Test fun `recreating during camera and reading resumes a two-photo review with one approval`() {
        editor.review(day, "dinner", LabelDraft(barcode = "00123457"))
        field("Servings").setText("2.3")
        tap("Read label photos")
        tap("Choose photos")
        val picker = shadowOf(host.get()).nextStartedActivityForResult
        host.recreate()
        host.get().activityResultRegistry.dispatchResult(picker.requestCode, android.app.Activity.RESULT_OK,
            android.content.Intent().setData(android.net.Uri.parse("content://photos/front")))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controls.any { it.text.contains("Oat Drink") })
        val activity = host.get()
        val info = activity.packageManager.resolveContentProvider("${activity.packageName}.capture",
            android.content.pm.PackageManager.GET_META_DATA)
        androidx.core.content.FileProvider().attachInfo(activity, checkNotNull(info))
        tap("Take photo")
        val request = shadowOf(host.get()).nextStartedActivityForResult
        assertTrue(request.intent.getBooleanExtra("photoOnly", false))
        val dir = java.io.File(activity.cacheDir, "label_photos").apply { mkdirs() }
        val file = java.io.File.createTempFile("label-", ".jpg", dir)
        val uri = androidx.core.content.FileProvider.getUriForFile(activity, "${activity.packageName}.capture", file)
        host.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(file.exists())
        assertTrue(dialog.isShowing)
        host.get().activityResultRegistry.dispatchResult(request.requestCode, android.app.Activity.RESULT_OK,
            android.content.Intent().putStringArrayListExtra("photos", arrayListOf(uri.toString())))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controls.any { it.text == "Reading photos…" })
        host.recreate()
        assertTrue(file.exists())
        Host.reading.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(file.exists())
        host.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, dialog.findViewById<ViewGroup>(R.id.capture_photos).childCount)
        tap("Use draft")
        host.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Oat Drink", field("Food name").text.toString())
        assertEquals("42", field("Energy (kcal)").text.toString())
        assertTrue(store.saved.isEmpty())
        field("Carbs (g)").setText("8")
        tap("Create and log")
        assertEquals(Entry(date = day, meal = "dinner", quantity = 2.3,
            food = Food("", "Oat Drink", "100 ml", 42.0, 2.0, 8.0, 0.0, "00123457")), store.saved.single().single())
    }

    @Test fun `log food covers the activity and both back controls return to the selected day`() {
        val screen = Robolectric.buildActivity(DailyHomeActivityTest.Host::class.java).setup()
        try {
            with(screen.get()) {
                val content = findViewById<ViewGroup>(android.R.id.content)
                val home = findViewById<View>(R.id.daily_home_root)
                val log = findViewById<View>(R.id.daily_home_log)
                fun showPicker() {
                    log.performClick()
                    shadowOf(Looper.getMainLooper()).idle()
                    assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
                    assertFalse(home.isShown)
                    val picker = content.descendants.filterIsInstance<TextView>().single { it.text == "Log food" }
                    assertTrue(picker.isShown)
                    val overlay = content.descendants.filterIsInstance<LogFoodPicker>().single()
                    assertEquals(content.height, overlay.height)
                    assertEquals(content.width, overlay.width)
                }
                showPicker()
                content.descendants.single { it.isShown && it.contentDescription == "Back" }.performClick()
                assertTrue(log.isShown)
                assertTrue(findViewById<View>(R.id.daily_home_today).isSelected)
                content.descendants.single { it.contentDescription == "Previous day" }.performClick()
                val date = store.requests.last()
                showPicker()
                onBackPressedDispatcher.onBackPressed()
                assertTrue(log.isShown)
                assertTrue(findViewById<View>(R.id.daily_home_diary).isSelected)
                assertTrue(content.descendants.filterIsInstance<TextView>().any { it.isShown && it.text == date.mealDate() })
                assertFalse(content.descendants.any { it is TextView && it.text == "Log food" })
            }
        } finally {
            screen.pause().stop().destroy()
        }
    }

    @Test @Config(qualifiers = "w320dp-h568dp-night")
    fun `picker starts at recent portions and searches the catalogue with filters and paging`() {
        val pie = Food("pie", "Apple pie", "1 slice", 200.0, recipe = true)
        val foods = listOf(oats, pie) + (1..12).map { Food("$it", "Apple $it", "100 g", 60.0) }
        store.state.value = store.state.value.copy(snapshot = store.state.value.snapshot.copy(foods = foods),
            favourites = setOf("pie"))
        editor.open(day, "breakfast")
        shadowOf(Looper.getMainLooper()).idle()
        fun shown(label: String) = controls.any { it.isShown && it.text == label }
        assertTrue(controls.single { it.text == "Recent" }.isSelected)
        assertTrue(shown("Copy breakfast") && shown("Review portions"))
        assertTrue(shown("Oats") && shown("40 g") && shown("140 kcal"))
        assertFalse(shown("Apple pie"))
        val query = field("Food or barcode")
        val footer = controls.single { it.text == "New food" }
        val rect = android.graphics.Rect()
        assertTrue(footer.getGlobalVisibleRect(rect))
        assertEquals(footer.height, rect.height())
        val initialTop = rect.top
        query.setText(" APPLE ")
        assertTrue(controls.single { it.text == "All" }.isSelected)
        assertTrue(shown("Apple pie"))
        assertFalse(shown("Apple 12"))
        tap("Show more")
        assertTrue(shown("Apple 12"))
        val scroll = picker!!.descendants.filterIsInstance<android.widget.ScrollView>().single()
        scroll.scrollTo(0, scroll.getChildAt(0).height)
        assertTrue(scroll.scrollY > 0)
        assertTrue(footer.getGlobalVisibleRect(rect))
        assertEquals(initialTop, rect.top)
        scroll.scrollTo(0, 0)
        tap("Recipes")
        assertTrue(shown("Apple pie") && !shown("Apple 1"))
        query.setText("app")
        assertTrue("Refining a search must keep an explicit filter", shown("Apple pie") && !shown("Apple 1"))
        tap("Favourites")
        assertTrue(shown("Apple pie") && !shown("Apple 1"))
        tap("Recent")
        assertTrue(shown("No foods found"))
        query.setText("96385074")
        assertTrue(shown("Scan") && shown("Look up barcode"))
        tap("Scan")
        assertEquals(1, Host.scans.size)
        Host.scans.single().cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(query.isAttachedToWindow)
        assertEquals("96385074", query.text.toString())
        assertTrue(store.codes.isEmpty())
    }

    @Test fun `picker changes meal and date before opening the portion form`() {
        editor.open(day, "dinner")
        tap("Dinner · Sat, 31 Oct 2026")
        tap("Breakfast")
        tap("Date: Sat, 31 Oct 2026")
        val calendar = dialog as android.app.DatePickerDialog
        calendar.updateDate(2026, 10, 2)
        calendar.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        tap("Done")
        assertTrue(controls.any { it.text == "Copy breakfast" && it.isShown })
        assertTrue("Copy must now offer the day before 2 Nov", controls.any { it.text == "Sun, 1 Nov 2026" && it.isShown })
        tap("Oats")
        assertTrue(picker == null)
        tap("Log food")
        assertEquals(entry.copy(id = "", revision = "", date = "2026-11-02"), store.saved.single().single())
        assertTrue(picker == null)
    }

    @Test fun `account change removes the picker and rejects taps on detached results`() {
        editor.open(day, "lunch")
        val scan = controls.single { it.text == "Scan" }
        val original = store.state.value
        store.state.value = original.copy(origin = "other")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(picker == null)
        store.state.value = original
        scan.performClick()
        assertTrue(Host.scans.isEmpty())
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
        assertEquals(entry to entry.copy(meal = "snack", quantity = 2.2), store.changes.single())
        assertTrue(store.saved.isEmpty())
    }

    private fun undo() {
        val root = host.get().window.decorView as ViewGroup
        root.descendants.filterIsInstance<TextView>().first { it.text == "Undo" }.performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `delete undo uses the returned token and never creates a replacement`() {
        editor.edit(entry)
        tap("Delete")
        assertEquals(entry to null, store.changes.single())
        undo()
        assertEquals(listOf("opaque"), store.undone)
        assertTrue(store.saved.isEmpty())
    }

    @Test fun `moving an entry keeps its revision and undo returns to the original day`() {
        editor.edit(entry)
        val form = dialog
        tap("Date: Sat, 31 Oct 2026")
        val calendar = dialog as android.app.DatePickerDialog
        calendar.updateDate(2026, 10, 2)
        calendar.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        form.findViewById<View>(android.R.id.button1).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(entry to entry.copy(date = "2026-11-02"), store.changes.single())
        undo()
        assertEquals(listOf("opaque"), store.undone)
        assertEquals(listOf("2026-11-02", day), dates)
    }

    @Test fun `undo cannot reach the same account number on another server`() {
        editor.edit(entry)
        tap("Delete")
        store.state.value = store.state.value.copy(origin = "other")
        undo()
        assertTrue(store.undone.isEmpty())
        assertTrue(store.saved.isEmpty())
    }

    @Test fun `copy keeps duplicate servings and submits one batch of new entries`() {
        val second = entry.copy(id = "b", revision = "v2", quantity = 3.0)
        val provisional = entry.copy(id = "local:pending", revision = "", food = oats.copy(id = ""))
        val pendingCopy = provisional.copy(id = "local:copy", sourceId = "z", sourceRevision = "v3")
        val source = Day(day, entries = listOf(entry, second, provisional, pendingCopy, entry.copy(id = "c", meal = "snack")))
        store.state.value = store.state.value.copy(snapshot = store.state.value.snapshot.copy(days = listOf(source)))
        editor.copy("2026-11-01", "breakfast")
        field("Servings").setText("0.7")
        tap("Lunch")
        tap("Copy meal")
        val target = "2026-11-01"
        val first = Entry(date = target, meal = "lunch", food = oats, quantity = 0.7)
        assertEquals(listOf(
            first.copy(sourceId = "a", sourceRevision = "v1"),
            first.copy(sourceId = "b", sourceRevision = "v2", quantity = 3.0),
            first.copy(food = provisional.food, quantity = 1.5),
            first.copy(food = pendingCopy.food, quantity = 1.5, sourceId = pendingCopy.id),
        ), store.saved.single())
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

    @Test fun `invalid barcode never reaches lookup and a correction uses its canonical code`() {
        editor.open(day, "breakfast")
        field("Food or barcode").setText("123")
        tap("Look up barcode")
        assertTrue(store.codes.isEmpty())
        field("Barcode").setText("0042100005264")
        tap("Look up barcode")
        assertEquals(listOf("042100005264"), store.codes)
    }

    @Test fun `manual fallback rejects a mistyped code but allows removing it without losing corrections`() {
        store.result.completeExceptionally(IllegalStateException("Offline"))
        editor.lookup(day, "lunch", "00123457")
        shadowOf(Looper.getMainLooper()).idle()
        tap("Enter details")
        field("Food name").setText("Milk")
        field("Serving size").setText("100 ml")
        for (label in listOf("Energy (kcal)", "Protein (g)", "Carbs (g)", "Fat (g)")) field(label).setText("1")
        field("Barcode").setText("00123458")
        tap("Create and log")
        assertTrue(store.saved.isEmpty())
        field("Barcode").setText("")
        tap("Create and log")
        assertEquals(Food("", "Milk", "100 ml", 1.0, 1.0, 1.0, 1.0), store.saved.single().single().food)
    }

    @Test fun `existing barcode goes directly to quantity and never creates a new food`() {
        store.result.complete(oats)
        editor.lookup(day, "breakfast", "00123457")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("00123457"), store.codes)
        tap("Log food")
        assertEquals(oats, store.saved.single().single().food)
    }

    @Test fun `scanner result after rotation starts one lookup for the original date and meal`() {
        editor.open(day, "snack")
        tap("Scan")
        host.recreate()
        Host.scans.single().complete("00123457")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("00123457"), store.codes)
        host.recreate()
        store.result.complete(oats)
        shadowOf(Looper.getMainLooper()).idle()
        tap("Log food")
        assertEquals(entry.copy(id = "", revision = "", meal = "snack"), store.saved.single().single())
        assertEquals(listOf("00123457"), store.codes)
        assertEquals(1, Host.scans.size)
    }

    @Test fun `known barcode keeps the match and edits through rotation and submits once`() {
        editor.lookup(day, "snack", "00123457")
        store.result.complete(oats)
        shadowOf(Looper.getMainLooper()).idle()
        field("Servings").setText("2.25")
        tap("Lunch")
        host.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(dialog.isShowing)
        assertEquals("2.25", field("Servings").text.toString())
        field("Servings").setText("2.2")
        val gate = CompletableDeferred<Unit>()
        store.saveGate = gate
        tap("Log food")
        host.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.findViewById<View>(android.R.id.button1).isEnabled)
        gate.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Entry(date = day, meal = "lunch", food = oats, quantity = 2.2), store.saved.single().single())
        assertEquals(listOf("00123457"), store.codes)
        assertEquals(listOf(day), dates)
        host.recreate()
        assertFalse(dialog.isShowing)
    }

    @Test fun `cancel and owner change both forget a known barcode match`() {
        store.result.complete(oats)
        editor.lookup(day, "snack", "00123457")
        shadowOf(Looper.getMainLooper()).idle()
        tap("Cancel")
        host.recreate()
        assertFalse(dialog.isShowing)
        editor.lookup(day, "snack", "00123457")
        shadowOf(Looper.getMainLooper()).idle()
        store.state.value = store.state.value.copy(origin = "other")
        shadowOf(Looper.getMainLooper()).idle()
        host.recreate()
        assertFalse(dialog.isShowing)
        assertTrue(store.saved.isEmpty())
    }

    @Test fun `new scanner result while paused survives rotation instead of reviving the previous lookup`() {
        editor.lookup(day, "snack", "00123457")
        editor.scan(day, "dinner")
        host.pause()
        Host.scans.single().complete("96385074")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("00123457"), store.codes)
        host.recreate().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("00123457", "96385074"), store.codes)
        assertTrue(store.stoppedLookup)
        store.result.complete(oats)
        shadowOf(Looper.getMainLooper()).idle()
        tap("Log food")
        assertEquals("dinner", store.saved.single().single().meal)
    }

    @Test fun `a scanner shortcut over an open review is still delivered after rotation`() {
        editor.review(day, "snack", LabelDraft("Rice"))
        editor.scan(day, "dinner")
        host.recreate()
        Host.scans.single().complete("00123457")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("00123457"), store.codes)
    }

    @Test fun `scanner cancellation after rotation never opens manual fallback or lookup`() {
        editor.scan(day, "lunch")
        host.recreate()
        Host.scans.single().cancel()
        shadowOf(Looper.getMainLooper()).idle()
        host.recreate()
        assertTrue(ShadowDialog.getLatestDialog()?.isShowing != true)
        assertTrue(store.codes.isEmpty())
        assertEquals(1, Host.scans.size)
    }

    @Test fun `scanner cannot cross accounts or replace a newer form after rotation`() {
        editor.scan(day, "lunch")
        host.recreate()
        val original = store.state.value
        store.state.value = original.copy(snapshot = Snapshot("other"))
        shadowOf(Looper.getMainLooper()).idle()
        store.state.value = original
        Host.scans.single().complete("00123457")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(store.codes.isEmpty())
        editor.scan(day, "lunch")
        host.recreate()
        editor.pick(day, oats, "snack")
        Host.scans.last().complete("00123457")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(store.codes.isEmpty())
        tap("Log food")
        assertEquals("snack", store.saved.single().single().meal)
    }

    @Test fun `scanner failure after rotation allows manual lookup on the new activity`() {
        editor.scan(day, "lunch")
        host.recreate()
        Host.scans.single().complete(null)
        shadowOf(Looper.getMainLooper()).idle()
        field("Barcode").setText("00123457")
        host.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        tap("Look up")
        assertEquals(listOf("00123457"), store.codes)
        tap("Cancel")
        host.recreate()
        assertFalse(dialog.isShowing)
        assertTrue(store.stoppedLookup)
    }

    @Test fun `recreating during lookup joins a single request and delivers the original destination once`() {
        editor.lookup(day, "dinner", "0042100005264")
        host.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(dialog.isShowing)
        assertFalse(store.stoppedLookup)
        store.result.complete(oats.copy(id = ""))
        shadowOf(Looper.getMainLooper()).idle()
        host.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("042100005264"), store.codes)
        tap("Create and log")
        assertEquals(Entry(date = day, meal = "dinner", food = oats.copy(id = "", barcode = "042100005264")),
            store.saved.single().single())
        host.recreate()
        assertFalse(dialog.isShowing)
    }

    @Test fun `recreated lookup cancels permanently on origin change`() {
        editor.lookup(day, "dinner", "00123457")
        host.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(dialog.isShowing)
        val original = store.state.value
        store.state.value = original.copy(origin = "other")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(store.stoppedLookup)
        store.state.value = original
        store.result.complete(oats)
        host.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
        assertEquals(listOf("00123457"), store.codes)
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
        tap("Copy breakfast")
        assertTrue(picker == null)
        val form = dialog
        tap("From Tue, 3 Nov 2026 · Breakfast")
        val calendar = dialog as android.app.DatePickerDialog
        calendar.updateDate(2026, 9, 31)
        calendar.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        form.findViewById<View>(android.R.id.button1).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(entry.copy(id = "", revision = "", date = "2026-11-04", sourceId = entry.id,
            sourceRevision = entry.revision), store.saved.single().single())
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

    @Test fun `review normalizes pasted spaces and blocks nonprintable label characters before queuing`() {
        editor.review(day, "lunch", LabelDraft("Oat\u00a0drink 🥛", "", "100\u202fml", 42.0, 2.0, 8.0, 0.0))
        for (bad in listOf("\u200b", "\u2028", "\u2029", "\ue000", "\u0378", "\uD834\uDD73")) {
            field("Serving size").setText("100${bad}ml")
            tap("Create and log")
            assertTrue(store.saved.isEmpty())
        }
        field("Serving size").setText("100\u202fml")
        tap("Create and log")
        val food = store.saved.single().single().food
        assertEquals("Oat drink 🥛", food.name)
        assertEquals("100 ml", food.serving)
    }

    @Test fun `manual food rejects oversized labels without submitting to offline queue`() {
        editor.open(day, "lunch")
        field("Food or barcode").setText("Oat flakes")
        tap("New food")
        assertTrue(picker == null)
        assertEquals("Oat flakes", field("Food name").text.toString())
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
    val changes = mutableListOf<Pair<Entry, Entry?>>()
    val undone = mutableListOf<String>()
    val codes = mutableListOf<String>()
    var result = CompletableDeferred<Food?>()
    var error: String? = null
    var saveGate: CompletableDeferred<Unit>? = null
    override suspend fun save(entries: List<Entry>) {
        error?.let { error(it) }
        saved.add(entries)
        saveGate?.await()
    }
    override suspend fun delete(entry: Entry) = error("Expected an undoable change")
    override suspend fun changeWithUndo(before: Entry, after: Entry?): String {
        error?.let { error(it) }
        changes.add(before to after)
        return "opaque"
    }
    override suspend fun undo(token: String) { undone.add(token) }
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