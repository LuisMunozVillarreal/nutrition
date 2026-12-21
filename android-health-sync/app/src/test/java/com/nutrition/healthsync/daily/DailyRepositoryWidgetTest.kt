package com.nutrition.healthsync.daily

import android.app.AlarmManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.widget.RemoteViews
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import com.nutrition.healthsync.R
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [WidgetPublishProbe::class])
class DailyRepositoryWidgetTest {
    @Suppress("DEPRECATION") // Robolectric exposes the alarm's PendingIntent only via operation.
    @Test fun `widget requests one non waking update at the next local midnight until disabled`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val alarms = shadowOf(context.getSystemService(AlarmManager::class.java))
        val widget = DiaryWidget()
        val provider = ComponentName(context, DiaryWidget::class.java)
        fun updates() = alarms.scheduledAlarms.filter { alarm ->
            alarm.operation?.let { shadowOf(it).savedIntent.component } == provider
        }
        // Exercise the receiver without running the network worker.
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor { }.build())
        try {
            val ids = intArrayOf(10)
            repeat(2) { widget.onUpdate(context, AppWidgetManager.getInstance(context), ids) }
            assertEquals(1, updates().size)
            val alarm = updates().single()
            val midnight = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault())
            assertEquals(midnight.toInstant().toEpochMilli(), alarm.triggerAtMs)
            assertEquals(AlarmManager.RTC, alarm.getType())
            assertTrue(alarm.windowLengthMs != 0L)
            val intent = shadowOf(alarm.operation).savedIntent
            assertEquals(AppWidgetManager.ACTION_APPWIDGET_UPDATE, intent.action)
            assertArrayEquals(ids, intent.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS))
            widget.onDisabled(context)
            assertTrue(updates().isEmpty())
        } finally {
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Test fun `widget identifies the date of its totals even if the next update is delayed`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val date = LocalDate.of(2026, 12, 31)
        val day = Day(date.toString(), entries = listOf(Entry(food = Food(kcal = 120.0))))
        val state = DiaryState(Snapshot(days = listOf(day)), signedIn = true, pending = 1)
        val view = DiaryWidget.render(context, state, date).apply(context, null)
        assertEquals("120 kcal", view.findViewById<TextView>(R.id.widget_balance).text.toString())
        assertTrue(view.findViewById<TextView>(R.id.widget_title).text.contains("31 Dec · 1 pending"))
        DiaryWidget.render(context, state, date.plusDays(1)).reapply(context, view)
        assertTrue(view.findViewById<TextView>(R.id.widget_title).text.contains("1 Jan"))
        assertFalse(view.findViewById<TextView>(R.id.widget_balance).text.contains("120"))
    }

    @Test fun `widget rendering holds the same lock as account hiding through publication`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        DiaryWidget.update(context)
        assertTrue(WidgetPublishProbe.locked)
    }
}

@Implements(AppWidgetManager::class)
class WidgetPublishProbe {
    @Implementation fun getAppWidgetIds(provider: ComponentName) = intArrayOf(10)
    @Implementation fun updateAppWidget(ids: IntArray, views: RemoteViews) {
        locked = Thread.holdsLock(DiaryDisk.LOCK)
    }

    companion object { var locked = false }
}
