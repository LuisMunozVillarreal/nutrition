package com.nutrition.healthsync.daily

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.nutrition.healthsync.BuildConfig
import com.nutrition.healthsync.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DailyEntryPointTest {
    @Test fun launcherOpensDiaryWithCorrectLabel() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val launcher = app.packageManager.getLaunchIntentForPackage(app.packageName)
        assertEquals("com.nutrition.healthsync.daily.DailyActivity", launcher?.component?.className)
        assertEquals(if (BuildConfig.IS_TESTING) "Nutrition Test" else "Nutrition", app.getString(R.string.app_name))
        val providers = app.packageManager.queryBroadcastReceivers(
            Intent("android.appwidget.action.APPWIDGET_UPDATE").setPackage(app.packageName), 0,
        )
        assertEquals(listOf("com.nutrition.healthsync.daily.DiaryWidget"), providers.map { it.activityInfo.name })
    }
}
