package com.nutrition.healthsync.daily

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.widget.RemoteViews
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [WidgetPublishProbe::class])
class DailyRepositoryWidgetTest {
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
