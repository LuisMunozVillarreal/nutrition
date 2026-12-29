package com.nutrition.healthsync.daily

import android.content.Intent
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.descendants
import com.google.android.material.chip.Chip
import com.nutrition.healthsync.MainActivity
import com.nutrition.healthsync.R
import com.nutrition.healthsync.SettingsActivity
import java.time.LocalDate
import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DailyHomeActivityTest {
    class Host : DailyActivity() {
        public override val store = MemoryStore()
        override suspend fun checkHealth() = "Review step access"
    }

    class MemoryStore : DiaryStore {
        val today = LocalDate.now().toString()
        val apple = Food(id = "a", name = "Apple", kcal = 60.0, protein = 0.5, carbs = 14.5)
        val pie = Food(id = "p", name = "Apple pie", recipe = true, kcal = 280.0)
        val day = Day(date = today, goal = 2000.0, proteinGoal = 100.0, steps = 0, entries = listOf(
            Entry(date = today, meal = "lunch", food = apple, quantity = 2.0),
        ))
        override val state = MutableStateFlow(DiaryState(
            snapshot = Snapshot("1", listOf(apple, pie), listOf(day)), signedIn = true,
        ))
        val requests = mutableListOf<String>()
        val discarded = mutableListOf<Int>()
        var offline = false
        override suspend fun refresh(date: String) {
            requests.add(date)
            check(!offline) { "Offline" }
        }
        override suspend fun favourite(food: Food) {
            state.value = state.value.copy(favourites = setOf(food.id))
        }
        override suspend fun discardConflict(index: Int) { discarded.add(index) }
        override suspend fun disconnect() = Unit
        override suspend fun save(entries: List<Entry>) = Unit
        override suspend fun delete(entry: Entry) = Unit
        val readings = mutableListOf<Measure>()
        override suspend fun measure(value: Measure) {
            readings.add(value)
            val current = state.value.snapshot
            state.value = state.value.copy(snapshot = current.copy(measurements = listOf(value) + current.measurements))
        }
        override suspend fun lookup(barcode: String): Food? = null
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun Host.views() = findViewById<ViewGroup>(android.R.id.content).descendants
    private fun Host.labels() = views().filterIsInstance<TextView>().map { it.text.toString() }.toList()
    private fun Host.tap(label: String) {
        views().first { it.contentDescription == label || (it is TextView && it.text.toString() == label) }.performClick()
        idle()
    }

    @Test
    @Config(qualifiers = "w320dp-h568dp")
    fun `one fixed bar keeps both actions within reach after scrolling`() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        try {
            with(controller.get()) {
                idle()
                val bar = findViewById<ViewGroup>(R.id.daily_home_tabs)
                val controls = bar.descendants.filterIsInstance<TextView>().filter { it.isShown && it.isClickable }.toList()
                assertEquals(listOf("Today", "Diary", "Log meal", "Log weight", "Foods"), controls.map { it.text.toString() })
                fun positions() = controls.map {
                    val rect = Rect()
                    assertTrue(it.getGlobalVisibleRect(rect))
                    assertTrue(rect.width() >= dp(48) && rect.height() >= dp(48))
                    assertEquals(it.height, rect.height())
                    assertEquals(0, it.layout.getEllipsisCount(it.lineCount - 1))
                    rect
                }
                val initial = positions()
                assertTrue(initial.zipWithNext().all { (a, b) -> a.right <= b.left && a.centerY() == b.centerY() })
                val scroll = findViewById<android.widget.ScrollView>(R.id.daily_home_scroll)
                scroll.scrollTo(0, scroll.getChildAt(0).height)
                idle()
                assertTrue(scroll.scrollY > 0)
                assertEquals(initial, positions())
                tap("Log weight")
                assertTrue(controls.first().isSelected)
                ShadowDialog.getLatestDialog().dismiss()
                idle()
                tap("Settings")
                assertTrue(labels().contains("Account and permissions"))
                assertFalse(controls.any { it.isSelected })
            }
            controller.recreate()
            idle()
            assertTrue(controller.get().labels().contains("Account and permissions"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h568dp")
    fun `Today offers weight entry without scrolling and saves a weight alone`() {
        val controller = Robolectric.buildActivity(Host::class.java)
        val host = controller.get()
        val store = host.store
        store.state.value = store.state.value.copy(snapshot = store.state.value.snapshot.copy(
            measurements = listOf(Measure(store.today, 73.0, 19.0), Measure(store.today, 72.5, 18.5)),
        ))
        controller.setup()
        try {
            idle()
            val button = host.views().filterIsInstance<TextView>().singleOrNull { it.text.toString() == "Log weight" }
            checkNotNull(button) { "Today needs a Log weight button" }
            val visible = Rect()
            assertTrue(button.getGlobalVisibleRect(visible))
            assertEquals(button.height, visible.height())
            assertTrue(visible.height() >= host.dp(48))
            host.tap("Log weight")
            val dialog = ShadowDialog.getLatestDialog()
            val weight = dialog.currentFocus as EditText
            assertTrue(weight.text.isEmpty())
            assertTrue(dialogLabels().any { it.contains("73") && it.contains("kg") })
            weight.setText("72.4")
            (dialog.window!!.decorView as ViewGroup).descendants.filterIsInstance<TextView>()
                .single { it.text.toString() == "Save another reading" }.performClick()
            idle()
            val reading = store.readings.single()
            assertEquals(72.4, reading.weight, 0.0)
            assertNull(reading.bodyFat)
            assertEquals(store.today, reading.date)
            assertFalse(dialog.isShowing)
            assertTrue(host.labels().contains("72.4 kg"))
            assertTrue(host.findViewById<View>(R.id.daily_home_today).isSelected)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    // Cross a local date boundary without waiting for midnight or changing the device clock.
    private fun afterDateChange(before: Host.() -> Unit = {}, check: Host.(String) -> Unit) {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("GMT-12:00"))
            val controller = Robolectric.buildActivity(Host::class.java).setup()
            idle()
            controller.get().before()
            TimeZone.setDefault(TimeZone.getTimeZone("GMT+14:00"))
            controller.get().check(LocalDate.now().toString())
            controller.pause().stop().destroy()
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    fun `midnight refreshes Today while foregrounded but does not move a diary selection`() {
        afterDateChange { today ->
            sendBroadcast(Intent(Intent.ACTION_DATE_CHANGED))
            idle()
            assertEquals(today, store.requests.last())
            assertTrue(labels().contains(today.mealDate()))
            tap("Previous day")
            val selected = LocalDate.parse(today).minusDays(1).toString()
            sendBroadcast(Intent(Intent.ACTION_DATE_CHANGED))
            idle()
            tap("Sync diary")
            assertEquals(selected, store.requests.last())
            assertTrue(labels().contains(selected.mealDate()))
        }
    }

    @Test
    fun `foreground sync rechecks Today before the date broadcast arrives`() {
        afterDateChange { today ->
            tap("Sync diary")
            assertEquals(today, store.requests.last())
            assertTrue(labels().contains(today.mealDate()))
        }
    }

    @Test
    fun `foreground scan in Foods follows Today unless a diary date was selected`() {
        afterDateChange(before = { searchRecipes() }) { today ->
            tap("Scan food")
            assertEquals(today, store.requests.last())
            assertTrue(labels().containsAll(listOf("Log for ${today.mealDate()}", "pie")))
        }
        afterDateChange(before = { tap("Previous day"); searchRecipes() }) {
            val selected = LocalDate.parse(store.today).minusDays(1).toString()
            sendBroadcast(Intent(Intent.ACTION_DATE_CHANGED))
            idle()
            tap("Sync diary")
            assertEquals(selected, store.requests.last())
            assertTrue(labels().contains("Log for ${selected.mealDate()}"))
        }
    }

    private fun dialogLabels() = (ShadowDialog.getLatestDialog().window!!.decorView as ViewGroup)
        .descendants.filterIsInstance<TextView>().map { it.text.toString() }.toList()

    @Test
    fun `foreground log rechecks Today before the date broadcast arrives`() {
        afterDateChange { today ->
            tap("Log meal")
            idle()
            assertTrue(views().any { it.isShown && it.contentDescription?.endsWith(today.mealDate()) == true &&
                it is TextView && it.text.endsWith(" · Today") })
        }
    }

    @Test
    fun `foreground copy targets Today before the date broadcast arrives`() {
        afterDateChange { today ->
            tap("Copy lunch")
            assertTrue(dialogLabels().contains("To ${today.mealDate()}"))
        }
    }

    @Test
    fun `Today groups macros and shows the latest weight even without activity`() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        try {
            with(controller.get()) {
                val yesterday = LocalDate.now().minusDays(1).toString()
                val original = store.state.value
                store.state.value = original.copy(snapshot = original.snapshot.copy(
                    days = listOf(store.day.copy(steps = null)),
                    measurements = listOf(Measure(yesterday, 78.3)),
                ))
                idle()
                assertTrue(labels().containsAll(listOf("78.3 kg", "Yesterday", "Weight")))
                assertFalse(labels().contains("0"))
                val macroTops = views().filterIsInstance<TextView>()
                    .filter { it.text.toString() in listOf("Protein", "Carbs", "Fat") }
                    .map { IntArray(2).also(it::getLocationOnScreen)[1] }.toList()
                assertEquals(3, macroTops.size)
                assertEquals(1, macroTops.distinct().size)
                tap("Weight history, 78.3 kg, Yesterday")
                assertTrue(dialogLabels().any { it.contains("78.3 kg") })
                ShadowDialog.getLatestDialog().dismiss()
                store.state.value = original.copy(snapshot = original.snapshot.copy(account = "other"))
                idle()
                assertFalse(labels().contains("78.3 kg"))
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `today shows nutrition, distinguishes zero steps, and routes health warning`() {
        val activity = Robolectric.buildActivity(Host::class.java).setup().get()
        idle()
        with(activity) {
            assertEquals(store.today, store.requests.last())
            assertTrue(labels().containsAll(listOf("1,880", "kcal left", "1 / 100 g", "Steps", "0", "Apple")))
            assertTrue(labels().containsAll(listOf("Breakfast", "Lunch", "Snack", "Dinner")))
            assertTrue(labels().contains("Review step access"))
            tap("Review Health Connect")
            assertEquals(MainActivity::class.java.name, shadowOf(this).nextStartedActivity.component?.className)
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-night")
    fun `diary requests selected day and restores it instead of showing today under yesterday`() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        val yesterday = LocalDate.now().minusDays(1).toString()
        with(controller.get()) {
            tap("Previous day")
            assertEquals(yesterday, store.requests.last())
            assertFalse(labels().contains("Apple"))
        }
        controller.recreate()
        idle()
        with(controller.get()) {
            assertEquals(yesterday, store.requests.last())
            assertTrue(findViewById<View>(R.id.daily_home_diary).isSelected)
            tap("Today")
            assertEquals(store.today, store.requests.last())
        }
    }

    @Test
    fun `foods combines live search and recipe filter and favourite changes`() {
        with(Robolectric.buildActivity(Host::class.java).setup().get()) {
            tap("Foods")
            val search = views().filterIsInstance<EditText>().first()
            search.setText(" PIE ")
            assertFalse(labels().contains("Apple"))
            assertTrue(labels().contains("Apple pie"))
            search.setText("")
            tap("Recipes")
            assertFalse(labels().contains("Apple"))
            tap("Favourite Apple pie")
            tap("Favourites")
            assertTrue(labels().contains("Apple pie"))
            assertEquals(setOf("p"), store.state.value.favourites)
        }
    }

    private fun Host.searchRecipes() {
        tap("Foods")
        views().filterIsInstance<EditText>().first().setText("pie")
        tap("Recipes")
    }

    private fun Host.assertFreshSearch() {
        assertEquals("", views().filterIsInstance<EditText>().first().text.toString())
        assertEquals("All", views().filterIsInstance<Chip>().single { it.isChecked }.text.toString())
        assertTrue(labels().contains("Apple"))
    }

    @Test
    fun `foods keeps search only for the current owner on the same tab`() {
        with(Robolectric.buildActivity(Host::class.java).setup().get()) {
            searchRecipes()
            val original = store.state.value
            store.state.value = original.copy(pending = 1)
            idle()
            assertTrue(labels().contains("pie"))
            store.state.value = original.copy(origin = "other")
            idle()
            assertFreshSearch()
            searchRecipes()
            store.state.value = store.state.value.copy(snapshot = original.snapshot.copy(account = "2"))
            idle()
            assertFreshSearch()
        }
    }

    @Test
    fun `signing out while away from foods clears the search even for a returning account`() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        with(controller.get()) {
            searchRecipes()
            tap("Settings")
            controller.pause().stop()
            val original = store.state.value
            store.state.value = DiaryState()
            idle()
            store.state.value = original
            controller.restart().start().resume()
            idle()
            tap("Foods")
            assertFreshSearch()
        }
    }

    @Test
    fun `foods restores a search only for the matching owner`() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        controller.get().searchRecipes()
        controller.recreate()
        idle()
        with(controller.get()) {
            assertTrue(labels().contains("pie"))
            assertTrue(views().filterIsInstance<Chip>().single { it.isChecked }.text == "Recipes")
            store.state.value = store.state.value.copy(origin = "other")
            idle()
            searchRecipes()
        }
        controller.recreate()
        idle()
        controller.get().assertFreshSearch()
    }

    @Test
    fun `copy is available even if the editor must fetch an older source day`() {
        with(Robolectric.buildActivity(Host::class.java).setup().get()) {
            assertTrue(views().any { it.contentDescription == "Copy breakfast" })
            tap("Diary")
            assertTrue(views().any { it.contentDescription == "Copy dinner" })
            assertTrue(labels().contains("Protein 1 g · Carbs 29 g · Fat 0 g"))
        }
    }

    @Test
    fun `pending changes explain provisional goals even when sync fails`() {
        with(Robolectric.buildActivity(Host::class.java).setup().get()) {
            val day = store.day.copy(goal = null, proteinGoal = null)
            val snapshot = store.state.value.snapshot.copy(days = listOf(day))
            store.state.value = store.state.value.copy(pending = 1, snapshot = snapshot)
            idle()
            assertTrue(labels().any { it.contains("Goals are provisional until sync completes.") })
            assertTrue(labels().contains("kcal eaten"))
            assertFalse(labels().contains("kcal left"))
            assertFalse(labels().contains("No calorie goal"))
            store.offline = true
            tap("Sync now")
            assertTrue(labels().any { it.contains("Offline") })
            assertTrue(labels().any { it.contains("Goals are provisional until sync completes.") })
        }
    }

    @Test
    fun `an offline refresh keeps the cached day and retry clears the warning`() {
        val controller = Robolectric.buildActivity(Host::class.java)
        controller.get().store.offline = true
        with(controller.setup().get()) {
            idle()
            assertTrue(labels().containsAll(listOf("Offline", "Apple")))
            store.offline = false
            tap("Retry")
            assertFalse(labels().contains("Offline"))
            assertTrue(labels().contains("Apple"))
        }
    }

    @Test
    fun `signed out widget log opens account once after the first refresh`() {
        val intent = Intent().putExtra("open", "log")
        val controller = Robolectric.buildActivity(Host::class.java, intent)
        controller.get().store.state.value = DiaryState()
        val activity = controller.setup().get()
        idle()
        assertEquals(SettingsActivity::class.java.name, shadowOf(activity).nextStartedActivity?.component?.className)
        controller.pause().resume()
        idle()
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun `settings shortcut and repeated system insets keep the navigation usable`() {
        val intent = Intent().putExtra("open", "settings")
        val activity = Robolectric.buildActivity(Host::class.java, intent).setup().get()
        assertTrue(activity.labels().contains("Account and permissions"))
        val root = activity.findViewById<View>(R.id.daily_home_root)
        val bars = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(4, 50, 4, 32)).build()
        repeat(2) { ViewCompat.dispatchApplyWindowInsets(root, bars) }
        assertEquals(50, root.paddingTop)
        assertEquals(32, root.paddingBottom)
    }

    @Test
    fun `discard confirmation cannot target the same account number on a different server`() {
        with(Robolectric.buildActivity(Host::class.java).setup().get()) {
            store.state.value = store.state.value.copy(problems = listOf("Lunch was edited elsewhere"))
            tap("Settings")
            tap("Discard local change")
            val dialog = ShadowDialog.getLatestDialog()
            assertTrue(dialog.isShowing)
            store.state.value = store.state.value.copy(origin = "other")
            idle()
            assertFalse(dialog.isShowing)
            dialog.findViewById<View>(android.R.id.button1).performClick()
            idle()
            assertTrue(store.discarded.isEmpty())
        }
    }

    @Test
    fun `background sign out removes an open discard prompt even when the owner returns`() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        with(controller.get()) {
            val original = store.state.value.copy(problems = listOf("Lunch was edited elsewhere"))
            store.state.value = original
            tap("Settings")
            tap("Discard local change")
            val dialog = ShadowDialog.getLatestDialog()
            store.state.value = original.copy(pending = 2)
            idle()
            assertTrue(dialog.isShowing)
            controller.pause().stop()
            store.state.value = DiaryState()
            idle()
            assertFalse(dialog.isShowing)
            store.state.value = original
            controller.restart().start().resume()
            idle()
            assertFalse(dialog.isShowing)
            assertTrue(store.discarded.isEmpty())
        }
        controller.pause().stop().destroy()
    }

    @Test
    fun `settings opens account and asks before discarding the named local change`() {
        with(Robolectric.buildActivity(Host::class.java).setup().get()) {
            store.state.value = store.state.value.copy(pending = 2, problems = listOf("Lunch was edited elsewhere"))
            idle()
            tap("Settings")
            assertTrue(labels().contains("Lunch was edited elsewhere"))
            tap("Discard local change")
            assertTrue(store.discarded.isEmpty())
            ShadowDialog.getLatestDialog().findViewById<View>(android.R.id.button1).performClick()
            idle()
            assertEquals(listOf(0), store.discarded)
            store.state.value = DiaryState()
            idle()
            tap("Sign in")
            assertEquals(SettingsActivity::class.java.name, shadowOf(this).nextStartedActivity.component?.className)
        }
    }
}
