package com.nutrition.healthsync.daily

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

class DiarySyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        val store = diary(applicationContext) as DailyRepository
        // Keep WorkManager responsible until expiry, without holding either
        // lock. After cancellation or process death, re-read the saved deadline.
        while (true) {
            val wait = store.syncPending()
            if (wait == 0L) break
            delay(wait)
        }
        Result.success()
    } catch (error: DiaryError) {
        // Reauthorization needs user interaction. Do not poison later requests
        // appended to the same chain after sign-in.
        if (error.retry) Result.retry() else Result.success()
    }

    companion object {
        internal const val NAME = "diary-pending"

        internal fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<DiarySyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            // KEEP could drop a save between the last queue read and completion.
            runBlocking {
                WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
                    .await()
            }
        }

        internal fun cancel(context: Context) {
            runBlocking { WorkManager.getInstance(context).cancelUniqueWork(NAME).await() }
        }
    }
}
