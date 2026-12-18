package com.nutrition.healthsync.daily

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.nutrition.healthsync.R
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class DiaryWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "diary-widget-update", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<WidgetRefresh>().build(),
        )
        // Reuse the normal update path. An inexact RTC alarm won't wake a sleeping phone.
        val zone = ZoneId.systemDefault()
        val midnight = LocalDate.now(zone).plusDays(1).atStartOfDay(zone)
        context.getSystemService(AlarmManager::class.java)?.set(
            AlarmManager.RTC, midnight.toInstant().toEpochMilli(), rollover(context, ids),
        )
    }

    override fun onDisabled(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(rollover(context, intArrayOf()))
    }

    private fun rollover(context: Context, ids: IntArray) = PendingIntent.getBroadcast(
        context, 0, Intent(context, DiaryWidget::class.java)
            .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        fun update(context: Context) = synchronized(DiaryDisk.LOCK) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(context, DiaryWidget::class.java))
            if (ids.isEmpty()) return
            manager.updateAppWidget(ids, render(context, diary(context).state.value, LocalDate.now()))
        }

        internal fun render(context: Context, state: DiaryState, date: LocalDate): RemoteViews {
            val (balance, macros) = widgetSummary(state, date.toString())
            val views = RemoteViews(context.packageName, R.layout.diary_widget)
            val label = buildString {
                append(context.getString(R.string.app_name))
                if (state.signedIn) append(" · ").append(date.format(DateTimeFormatter.ofPattern("d MMM", Locale.UK)))
                if (state.pending > 0) append(" · ${state.pending} pending")
            }
            views.setTextViewText(R.id.widget_title, label)
            views.setTextViewText(R.id.widget_balance, balance)
            views.setTextViewText(R.id.widget_macros, macros)
            listOf(R.id.widget_open to "today", R.id.widget_log to "log", R.id.widget_scan to "scan").forEach { (id, target) ->
                val intent = Intent(context, DailyActivity::class.java).putExtra("open", target)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
                views.setOnClickPendingIntent(id, PendingIntent.getActivity(context, id, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            }
            return views
        }
    }
}

class WidgetRefresh(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            diary(applicationContext).refresh(LocalDate.now().toString())
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // An offline widget can still show the saved day. The next update will retry.
        }
        DiaryWidget.update(applicationContext)
        Result.success()
    }
}
