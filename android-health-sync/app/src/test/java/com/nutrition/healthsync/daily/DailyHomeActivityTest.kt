package com.nutrition.healthsync.daily

import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.descendants
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.nutrition.healthsync.MainActivity
import com.nutrition.healthsync.R
import com.nutrition.healthsync.SettingsActivity
import java.time.LocalDate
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
        override suspend fun measure(value: Measure) = Unit
        override suspend fun lookup(barcode: String): Food? = null
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun Host.views() = findViewById<ViewGroup>(android.R.id.content).descendants
    private fun Host.labels() = views().filterIsInstance<TextView>().map { it.text.toString() }.toList()
    private fun Host.tap(label: String) {
        views().first { it.contentDescription == label || (it is TextView && it.text.toString() == label) }.performClick()
        idle()
    }
    private fun Host.nav() = views().filterIsInstance<BottomNavigationView>().first()

    @Test
    fun `today shows nutrition, distinguishes zero steps, and routes health warning`() {
        val activity = Robolectric.buildActivity(Host::class.java).setup().get()
        idle()
        with(activity) {
            assertEquals(store.today, store.requests.last())
            assertTrue(labels().containsAll(listOf("1,880", "kcal remaining", "1 / 100 g", "0 steps", "Apple")))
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
            assertEquals(R.id.daily_home_diary, nav().selectedItemId)
            nav().selectedItemId = R.id.daily_home_today
            assertEquals(store.today, store.requests.last())
        }
    }

    @Test
    fun `foods combines live search and recipe filter and favourite changes`() {
        with(Robolectric.buildActivity(Host::class.java).setup().get()) {
            nav().selectedItemId = R.id.daily_home_foods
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

    @Test
    fun `copy is available even if the editor must fetch an older source day`() {
        with(Robolectric.buildActivity(Host::class.java).setup().get()) {
            assertTrue(views().any { it.contentDescription == "Copy breakfast" })
            nav().selectedItemId = R.id.daily_home_diary
            assertTrue(views().any { it.contentDescription == "Copy dinner" })
            assertTrue(labels().contains("Protein 1 g · Carbs 29 g · Fat 0 g"))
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
        assertEquals(R.id.daily_home_settings, activity.nav().selectedItemId)
        val root = activity.findViewById<View>(R.id.daily_home_root)
        val bars = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(4, 50, 4, 32)).build()
        repeat(2) { ViewCompat.dispatchApplyWindowInsets(root, bars) }
        assertEquals(50, root.paddingTop)
        assertEquals(32, root.paddingBottom)
    }

    @Test
    fun `settings opens account and asks before discarding the named local change`() {
        with(Robolectric.buildActivity(Host::class.java).setup().get()) {
            store.state.value = store.state.value.copy(pending = 2, problems = listOf("Lunch was edited elsewhere"))
            idle()
            nav().selectedItemId = R.id.daily_home_settings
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
