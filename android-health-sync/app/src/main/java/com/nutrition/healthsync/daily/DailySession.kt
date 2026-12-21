package com.nutrition.healthsync.daily

import android.content.Context
import com.nutrition.healthsync.health.HealthConnectDataSource
import com.nutrition.healthsync.health.HealthReadPermissions
import com.nutrition.healthsync.storage.AccountConnection
import com.nutrition.healthsync.storage.SecurePairingStore
import com.nutrition.healthsync.sync.PeriodicSyncScheduler
import com.nutrition.healthsync.sync.SyncCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant

@Volatile private var repository: DiaryStore? = null
private val repositoryLock = Any()

fun diary(context: Context): DiaryStore = repository ?: synchronized(repositoryLock) {
    repository ?: DailyRepository(context.applicationContext).also { repository = it }
}

suspend fun healthWarning(context: Context): String? = withContext(Dispatchers.IO) {
    val app = context.applicationContext
    try {
        val account = SecurePairingStore(app)
        val connection = account.accountConnection()
        if (connection != AccountConnection.CONNECTED) return@withContext null
        val health = HealthConnectDataSource(app)
        PeriodicSyncScheduler.reconcile(app)
        val receipt = account.load()?.lastReceipt
        val latest = SyncCoordinator(app).lastSync()
        when {
            !health.isAvailable() -> "Health Connect is unavailable"
            !HealthReadPermissions.canSyncAnything(health.grantedPermissions()) -> "Allow Health Connect access to sync activity"
            latest?.noUpload == true && (receipt == null || Instant.parse(latest.observedAt) > Instant.parse(receipt.acknowledgedAt)) ->
                "No activity sent on the last check"
            receipt == null -> null
            receipt.activities.size < receipt.plannedActivities -> "Some activities have not synced"
            receipt.skipped > 0 || receipt.skippedActivities > 0 -> "Some health records were skipped"
            else -> null
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        "Check Health Connect access"
    }
}
