package com.nutrition.healthsync.sync

import android.content.Context
import android.content.SharedPreferences
import com.nutrition.healthsync.BuildConfig
import com.nutrition.healthsync.daily.DiaryDisk
import com.nutrition.healthsync.daily.DiarySyncWorker
import com.nutrition.healthsync.daily.DailyRepository
import com.nutrition.healthsync.daily.diary
import com.nutrition.healthsync.auth.BrowserSignIn
import com.nutrition.healthsync.auth.TokenRenewal
import com.nutrition.healthsync.auth.RenewalRejectedException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.core.content.edit
import com.nutrition.healthsync.domain.EndpointConfig
import com.nutrition.healthsync.health.HealthConnectDataSource
import com.nutrition.healthsync.health.HealthReadPermissions
import com.nutrition.healthsync.network.ApiException
import com.nutrition.healthsync.network.HealthSyncApi
import com.nutrition.healthsync.network.StepUploadRecord
import com.nutrition.healthsync.network.StepsUploadResponse
import com.nutrition.healthsync.network.StepsUploadSummary
import com.nutrition.healthsync.storage.ActivityReceiptRecord
import com.nutrition.healthsync.storage.Pairing
import com.nutrition.healthsync.storage.SecurePairingStore
import com.nutrition.healthsync.storage.SyncReceipt
import com.nutrition.healthsync.storage.SyncReceiptRecord
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate

internal fun buildSyncReceipt(
    sent: List<StepUploadRecord>,
    response: StepsUploadResponse,
    acknowledgedAt: Instant,
): SyncReceipt {
    val sentByDate = sent.associateBy { it.date }
    val resultsByDate = response.records.associateBy { it.date }
    require(sentByDate.size == sent.size) { "Sent records contain duplicate dates" }
    require(resultsByDate.size == response.records.size) {
        "The sync response contains duplicate dates"
    }
    require(sentByDate.keys == resultsByDate.keys) {
        "The sync response does not match the sent dates"
    }
    val allowedStatuses = setOf("created", "updated", "unchanged", "skipped")
    require(response.records.all { it.status in allowedStatuses }) {
        "The sync response contains an unknown status"
    }
    require(response.records.count { it.status != "skipped" } == response.summary.processed) {
        "The processed count does not match the record statuses"
    }
    require(response.records.count { it.status == "skipped" } == response.summary.skipped) {
        "The skipped count does not match the record statuses"
    }
    return SyncReceipt(
        acknowledgedAt = acknowledgedAt.toString(),
        records = response.records.map { result ->
            val record = checkNotNull(sentByDate[result.date])
            SyncReceiptRecord(record.date, record.steps, result.status, result.reason)
        },
        processed = response.summary.processed,
        skipped = response.summary.skipped,
        stepsAcknowledged = true,
    )
}

private val SESSION_MUTEX = Mutex()

/** Diary and Health Connect must never rotate the same grant concurrently. */
internal suspend fun <T> sessionOperation(block: suspend () -> T): T =
    SESSION_MUTEX.withLock { withContext(Dispatchers.IO) { block() } }

internal fun renewalFor(context: Context, store: SecurePairingStore, api: HealthSyncApi) = TokenRenewal(
    store::load, store::save, { pairing, replacement ->
        // Failing to extend the offline binding only requires a fresh snapshot.
        // A damaged diary must not prevent Health Connect sync or revocation.
        runCatching { DiaryDisk.rotating(context, pairing, replacement) }
        api.refresh(pairing, replacement)
    },
) { Instant.now().epochSecond }

class SyncCoordinator(context: Context) {
    private val applicationContext = context.applicationContext
    private val pairingStore = SecurePairingStore(applicationContext)
    private val health = HealthConnectDataSource(applicationContext)
    private val api = HealthSyncApi()
    private val pairingGuard = PairingOperationGuard()
    private val statusStore = applicationContext.getSharedPreferences(STATUS_PREFERENCES, Context.MODE_PRIVATE)

    private fun renewal() = renewalFor(applicationContext, pairingStore, api)

    suspend fun beginSignIn(origin: String, name: String): String = sessionOperation {
        val pending = BrowserSignIn.start(origin, name, BuildConfig.APPLICATION_ID, Instant.now().epochSecond)
        pairingStore.savePending(pending)
        BrowserSignIn.browserUrl(pending)
    }

    suspend fun finishSignIn(callback: String): Boolean = sessionOperation {
        val pending = pairingStore.pending() ?: throw SyncException("No sign-in is in progress. Start again.")
        val code = BrowserSignIn.complete(pending, callback, Instant.now().epochSecond)
        if (code == null) {
            pairingStore.savePending(null)
            return@sessionOperation false
        }
        val tokens = api.exchangeCode(pending, code)
        pairingStore.save(Pairing(
            pending.baseUrl, tokens.accessToken, refreshToken = tokens.refreshToken,
            accessExpiresAt = Instant.now().epochSecond + tokens.expiresIn,
        ))
        (diary(applicationContext) as? DailyRepository)?.hide()
        statusStore.edit { clear() }
        pairingStore.savePending(null)
        true
    }

    suspend fun disconnect() = sessionOperation {
        val pairing = DailyRepository(applicationContext, api).prepareDisconnect()
        // Settings can be destroyed while revocation is in flight. No new
        // session may start until local cleanup for that same grant finishes.
        withContext(NonCancellable) {
            // The archive is already blocked. Hide it even if revocation fails.
            (diary(applicationContext) as? DailyRepository)?.hide()
            if (pairing?.refreshToken != null) {
                // Finish an ambiguous rotation first so revocation uses the current credential.
                val active = if (pairing.pendingRefreshToken != null && !pairing.signInRequired) renewal().active() else pairing
                // Keep local recovery state unless revocation succeeds.
                api.revoke(active)
            }
            // Exclude offline edits as well as sync. A failed wipe leaves the
            // credential in place for retry, never an unidentifiable archive.
            synchronized(DiaryDisk.LOCK) {
                DiaryDisk(applicationContext).forget(pairing)
                clearPairing()
            }
            DiarySyncWorker.cancel(applicationContext)
            PeriodicSyncScheduler.cancel(applicationContext)
        }
    }

    suspend fun pair(baseUrlInput: String, code: String, deviceName: String): Pairing = sessionOperation {
        val operation = pairingGuard.snapshot()
        val baseUrl = EndpointConfig.normalize(baseUrlInput)
        require(code.trim().matches(Regex("\\d{12}"))) {
            "The pairing code must contain 12 digits"
        }
        require(deviceName.isNotBlank()) { "Enter a device name" }
        val response = api.pair(baseUrl, code.trim(), deviceName.trim())
        if (!pairingGuard.isCurrent(operation)) {
            throw SyncException("Pairing was cancelled before it completed")
        }
        Pairing(baseUrl, response.token).also {
            pairingStore.save(it)
            (diary(applicationContext) as? DailyRepository)?.hide()
        }
    }

    suspend fun syncNow(requireBackgroundPermission: Boolean = false): SyncResult = sessionOperation {
        var pairing = pairingStore.load() ?: throw SyncException("Connect this device first")
        if (pairing.signInRequired) throw SyncException("Sign in again to connect this device")
        if (!health.isAvailable()) throw SyncException("Health Connect is unavailable")
        val granted = health.grantedPermissions()
        if (!HealthReadPermissions.canSyncAnything(granted)) {
            throw SyncException("Allow access to steps or Garmin activities first")
        }
        if (requireBackgroundPermission && HealthConnectDataSource.READ_IN_BACKGROUND !in granted) {
            throw SyncException("Background health-data access is missing")
        }

        val observedAt = Instant.now()
        val records = if (HealthReadPermissions.canReadSteps(granted)) {
            health.readDailySteps().map { it.toUploadRecord(observedAt) }
        } else null
        val activities = if (HealthReadPermissions.canReadActivities(granted)) {
            health.readGarminActivities().map { it.toUploadRecord() }
        } else emptyList()
        suspend fun <T> upload(block: suspend (Pairing) -> T): T = try {
            pairing = renewal().active()
            try {
                block(pairing)
            } catch (error: ApiException) {
                if (error.statusCode != 401 || pairing.refreshToken == null) throw error
                pairing = renewal().active(force = true)
                block(pairing)
            }
        } catch (error: ApiException) {
            if (error.statusCode == 401) {
                // Renewal may already have persisted a newer credential snapshot.
                pairingStore.load()?.let { pairingStore.save(it.copy(signInRequired = true)) }
            }
            if (error.statusCode == 401 || error is RenewalRejectedException) {
                // Retain the encrypted credential/receipt. An ambiguous transport or
                // persistence failure must not permanently destroy authorization.
                PeriodicSyncScheduler.cancel(applicationContext)
                (diary(applicationContext) as? DailyRepository)?.hide()
                throw SyncException(
                    "Pairing expired or was revoked. Connect this device again.",
                    error,
                )
            }
            throw error
        }
        var receipt = SyncReceipt(
            observedAt.toString(), emptyList(), processed = 0, skipped = 0, stepsAcknowledged = false,
        )
        fun saveReceipt(acknowledged: SyncReceipt) {
            val next = acknowledged.copy(plannedActivities = activities.size)
            try {
                pairingStore.save(pairing.copy(lastReceipt = next))
                receipt = next
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                throw SyncException("Health data reached Nutrition, but this device could not save the sync receipt", error)
            }
        }
        val summaries = mutableListOf<StepsUploadSummary>()
        if (records != null) {
            val response = upload { active ->
                api.uploadSteps(active.baseUrl, active.token, records)
            }
            val stepReceipt = runCatching {
                buildSyncReceipt(records, response, Instant.now())
            }.getOrElse { error ->
                throw SyncException("The server returned an inconsistent sync receipt", error)
            }
            saveReceipt(stepReceipt)
            summaries.add(response.summary)
        }
        activities.chunked(MAX_ACTIVITIES_PER_UPLOAD).forEach { batch ->
            val summary = upload { active -> api.uploadActivities(active.baseUrl, active.token, batch).summary }
            val counts = listOf(summary.created, summary.updated, summary.unchanged, summary.skipped)
            if (counts.any { it !in 0..batch.size } || counts.sum() != batch.size) {
                throw SyncException("The server returned an inconsistent activity receipt")
            }
            saveReceipt(receipt.copy(
                acknowledgedAt = Instant.now().toString(),
                skippedActivities = receipt.skippedActivities + summary.skipped,
                activities = receipt.activities + batch.map {
                    ActivityReceiptRecord(it.type, it.startTime, it.endTime, it.activeKcals, it.distanceKm)
                },
            ))
            summaries.add(summary)
        }
        statusStore.edit {
            putString(KEY_LAST_SYNC, observedAt.toString())
            putInt(KEY_LAST_COUNT, summaries.sumOf { it.processed })
            putBoolean(KEY_NO_UPLOAD, summaries.isEmpty())
        }
        SyncResult(summaries.sumOf { it.processed }, summaries.sumOf { it.skipped }, observedAt)
    }

    fun savedServerAddress(): String? = pairingStore.load()?.baseUrl

    fun pairing(): Pairing? = pairingStore.load()?.takeUnless { it.signInRequired }

    fun accountConnectionUpdates() = pairingStore.accountConnectionUpdates()

    private fun clearPairing() {
        pairingGuard.invalidate()
        pairingStore.clear()
        statusStore.edit { clear() }
    }

    data class CompletedSync(val observedAt: String, val noUpload: Boolean)

    fun lastSync(): CompletedSync? {
        val status = statusStore.all
        val observedAt = status[KEY_LAST_SYNC] as? String ?: return null
        return CompletedSync(observedAt, status[KEY_NO_UPLOAD] == true)
    }

    // A check that sends nothing updates the attempt, not the last encrypted receipt.
    fun completionUpdates(): Flow<CompletedSync?> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY_LAST_SYNC) trySend(lastSync())
        }
        statusStore.registerOnSharedPreferenceChangeListener(listener)
        trySend(lastSync())
        awaitClose { statusStore.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate()

    fun receiptUpdates(): Flow<SyncReceipt?> = pairingStore.receiptUpdates()

    data class SyncResult(
        val recordsProcessed: Int,
        val recordsSkipped: Int,
        val observedAt: Instant,
    )

    private companion object {
        const val STATUS_PREFERENCES = "health_sync_status"
        const val KEY_LAST_SYNC = "last_sync"
        const val KEY_LAST_COUNT = "last_count"
        const val KEY_NO_UPLOAD = "no_upload"
        const val MAX_ACTIVITIES_PER_UPLOAD = 100
    }
}

internal class PairingOperationGuard {
    private var generation: Long = 0

    @Synchronized
    fun snapshot(): Long = generation

    @Synchronized
    fun invalidate() {
        generation += 1
    }

    @Synchronized
    fun isCurrent(operation: Long): Boolean = operation == generation
}

class SyncException(message: String, cause: Throwable? = null) : Exception(message, cause)