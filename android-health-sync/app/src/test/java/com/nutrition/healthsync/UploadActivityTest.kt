package com.nutrition.healthsync

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.descendants
import androidx.test.core.app.ApplicationProvider
import com.nutrition.healthsync.storage.ActivityReceiptRecord
import com.nutrition.healthsync.storage.SyncReceipt
import com.nutrition.healthsync.storage.SyncReceiptRecord
import java.time.OffsetDateTime
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UploadActivityTest {
    class Screen : UploadActivity() {
        val receipts = MutableStateFlow<SyncReceipt?>(mixed)
        override fun receiptUpdates() = receipts

        fun labels(): List<TextView> {
            shadowOf(Looper.getMainLooper()).idle()
            return findViewById<ViewGroup>(android.R.id.content).descendants
                .filterIsInstance<TextView>().filter { it.isShown }.toList()
        }

        fun lines() = labels().map { it.text.toString() }
        fun click(text: String) = labels().single { it.text.toString() == text }.performClick()
    }

    @Test
    fun `groups by source date then instant and filters only identifiable skipped rows`() {
        Robolectric.buildActivity(Screen::class.java).setup().use { controller ->
            val screen = controller.get()
            val all = screen.lines()
            val expected = listOf(
                "Last upload", "1 day of steps accepted, 1 skipped", "3 of 4 Garmin activities acknowledged",
                "Add a plan day for 24 Oct in Nutrition, then sync again.", "All records", "Skipped (2)",
                "26 OCT 2026", "Running", "00:05 +02:00 · 32 min", "25 OCT 2026", "Walking",
                "01:10 GMT · 32 min", "Cycling", "6,284 steps", "Updated", "24 OCT 2026",
                "9,517 steps", "No plan day for this date", "Skipped",
            )
            assertEquals(expected, all.filter { it in expected })
            assertEquals(3, all.count { it == "5.2 km · 314 active kcal" })
            assertEquals(1, all.count { it.startsWith("Confirmed ") })
            screen.click("Skipped (2)")
            val filtered = screen.lines()
            assertTrue(filtered.contains("9,517 steps"))
            assertTrue(filtered.any { it.contains("1 Garmin activity skipped") && it.contains("which") })
            assertFalse(filtered.any { it in listOf("Running", "Walking", "Cycling", "25 OCT 2026", "6,284 steps") })
            screen.click("All records")
            assertEquals(all, screen.lines())
        }
    }

    @Test
    fun `filter survives recreation and clears when the receipt changes to an empty upload`() {
        Robolectric.buildActivity(Screen::class.java).setup().use { controller ->
            controller.get().click("Skipped (2)")
            controller.recreate()
            val screen = controller.get()
            assertFalse(screen.lines().contains("Running"))
            assertTrue(screen.lines().contains("9,517 steps"))
            controller.pause().stop()
            screen.receipts.value = SyncReceipt(mixed.acknowledgedAt, emptyList(), 0, 0)
            assertEquals(0, screen.receipts.subscriptionCount.value)
            controller.restart().start().resume().visible()
            assertTrue(screen.lines().contains("No daily step totals were sent"))
            assertTrue(screen.lines().any { it.startsWith("Confirmed ") })
            assertFalse(screen.labels().single { it.text.toString() == "Skipped (0)" }.isEnabled)
            screen.receipts.value = mixed.copy(records = emptyList(), processed = 0, skipped = 0, stepsAcknowledged = false)
            assertFalse(screen.lines().any { it.contains("steps") })
            assertTrue(screen.lines().contains("Running"))
            screen.click("Skipped (1)")
            assertFalse(screen.lines().contains("Running"))
            assertTrue(screen.lines().any { it.contains("1 Garmin activity skipped") })
            screen.receipts.value = null
            assertEquals(listOf("Last upload", "No health data uploads acknowledged yet"), screen.lines())
        }
    }

    @Test
    fun `legacy counts and known reasons do not invent which other day was skipped`() {
        Robolectric.buildActivity(Screen::class.java).setup().use { controller ->
            val screen = controller.get()
            screen.receipts.value = SyncReceipt(mixed.acknowledgedAt, listOf(
                SyncReceiptRecord("2026-10-20", 100, "skipped", "ambiguous_plan_day"),
                SyncReceiptRecord("2026-10-21", 200, "skipped", "day_changed_retry"),
                SyncReceiptRecord("2026-10-22", 300, "skipped"),
                SyncReceiptRecord("2026-10-23", 400),
                SyncReceiptRecord("2026-10-24", 500),
            ), 1, 4)
            screen.click("Skipped (4)")
            val lines = screen.lines()
            assertTrue(lines.containsAll(listOf("Duplicate plan days for this date", "Changed during sync, try again", "Not synced")))
            assertFalse(lines.contains("400 steps") || lines.contains("500 steps"))
            assertTrue(lines.any { it.contains("1 skipped day") && it.contains("not identified") })
        }
    }

    @Test
    fun `system bars are applied once and back closes the screen`() {
        Robolectric.buildActivity(UploadActivity::class.java).setup().use { controller ->
            val screen = controller.get()
            val root = screen.findViewById<View>(R.id.upload_root)
            val bars = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 62, 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 39)).build()
            repeat(2) { ViewCompat.dispatchApplyWindowInsets(root, bars) }
            assertEquals(62, root.paddingTop)
            assertEquals(39, root.paddingBottom)
            screen.findViewById<View>(R.id.upload_back).performClick()
            assertTrue(screen.isFinishing)
        }
    }

    @Test
    fun `last upload is a private destination`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val component = ComponentName(context, "com.nutrition.healthsync.UploadActivity")
        val info = context.packageManager.resolveActivity(Intent().setComponent(component), 0)
        assertNotNull(info)
        assertFalse(requireNotNull(info).activityInfo.exported)
    }
}
private fun workout(type: String, start: String) = ActivityReceiptRecord(
    type, start, OffsetDateTime.parse(start).plusMinutes(32).toString(), 314, 5.2,
)

private val mixed = SyncReceipt(
    "2026-10-27T09:15:00Z",
    listOf(
        SyncReceiptRecord("2026-10-24", 9517, "skipped", "missing_plan_day"),
        SyncReceiptRecord("2026-10-25", 6284, "updated"),
    ), 1, 1,
    activities = listOf(
        workout("cycle", "2026-10-25T01:50:00+01:00"),
        workout("walk", "2026-10-25T01:10:00Z"),
        workout("run", "2026-10-26T00:05:00+02:00"),
    ), plannedActivities = 4, skippedActivities = 1,
)
