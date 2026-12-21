package com.nutrition.healthsync.daily

import android.content.Context
import com.nutrition.healthsync.auth.RenewalRejectedException
import com.nutrition.healthsync.network.ApiException
import com.nutrition.healthsync.network.HealthSyncApi
import com.nutrition.healthsync.network.HealthSyncJson
import com.nutrition.healthsync.storage.AccountConnection
import com.nutrition.healthsync.storage.Pairing
import com.nutrition.healthsync.storage.SecurePairingStore
import com.nutrition.healthsync.sync.renewalFor
import com.nutrition.healthsync.sync.sessionOperation
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

private const val SIGN_IN = "Sign in again in Settings to allow diary access."
private const val OFFLINE = "Could not reach Nutrition. Check your connection and retry."
private const val STORAGE = "Could not access the diary on this device. Check free space and retry."

internal class DiaryError(message: String, val retry: Boolean = false) : IllegalStateException(message)

@Serializable
private data class LookupResult(val food: Food?)

internal class DailyRepository(
    context: Context,
    private val api: HealthSyncApi = HealthSyncApi(),
    private val schedule: () -> Unit = { DiarySyncWorker.schedule(context) },
    private val widget: () -> Unit = { DiaryWidget.update(context) },
    private val now: () -> Long = System::currentTimeMillis,
) : DiaryStore {
    private val app = context.applicationContext
    private val credentials by lazy { SecurePairingStore(app) }
    private val disk by lazy { DiaryDisk(app) }
    private val renewal by lazy { renewalFor(app, credentials, api) }
    private val json = HealthSyncJson.codec
    private val visible = MutableStateFlow(DiaryState())
    override val state = visible.asStateFlow()
    @Volatile private var owner: Pair<String, String>? = null

    private fun publish(pairing: Pairing?, queue: DiaryQueue?) {
        owner = if (pairing != null && queue != null) pairing.baseUrl to queue.base.account else null
        visible.value = queue?.state()?.copy(origin = checkNotNull(pairing).baseUrl) ?: DiaryState()
        // A broken launcher must not turn a committed Save into a duplicate on retry.
        runCatching { widget() }
    }

    /** Called under the session mutex when replacing the account, even if the
     * new account is on the same server. Keep its predecessor's archive private. */
    internal fun hide() = synchronized(DiaryDisk.LOCK) { publish(null, null) }

    private inline fun <T> local(block: (DiaryCache, Pairing, DiaryQueue?) -> T): T = synchronized(DiaryDisk.LOCK) {
        val pairing = credentials.load()
        if (pairing == null || pairing.signInRequired || pairing.refreshToken.isNullOrBlank()) {
            publish(null, null)
            if (pairing == null && credentials.accountConnection() != AccountConnection.DISCONNECTED) {
                throw DiaryError("Saved sign-in is temporarily unavailable. Retry after unlocking the phone.", retry = true)
            }
            throw DiaryError(SIGN_IN)
        }
        val cache = disk.read()
        val active = cache.current(pairing)
        if (active == null && owner != null) publish(null, null)
        block(cache, pairing, active)
    }

    private fun commit(cache: DiaryCache, pairing: Pairing) {
        disk.write(cache)
        publish(pairing, cache.current(pairing))
    }

    private suspend fun <T> onDisk(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (error: DiaryError) {
            throw error
        } catch (error: ApiException) {
            if (error.statusCode == 401 || error.statusCode == 403 || error is RenewalRejectedException) {
                throw DiaryError(SIGN_IN)
            }
            throw DiaryError(OFFLINE, retry = error.retryable)
        } catch (_: kotlinx.serialization.SerializationException) {
            throw DiaryError("Could not read the diary. Update Nutrition and retry.", retry = true)
        } catch (_: Exception) {
            throw DiaryError(STORAGE, retry = true)
        }
    }

    /** Bind the edit to the screen's owner before dispatching. No network
     * request holds the disk lock, so an upload cannot overwrite a later save. */
    private suspend fun edit(change: DiaryQueue.() -> DiaryQueue) {
        val expected = owner
        onDisk {
            local { cache, pairing, current ->
                if (current == null || expected != (pairing.baseUrl to current.base.account)) {
                    throw DiaryError("Open the diary online for this account first.")
                }
                val next = try {
                    current.change()
                } catch (error: IllegalStateException) {
                    throw DiaryError(error.message ?: "Reopen the diary before editing.")
                }
                // Durably schedule first. The worker waits on this lock, so even a
                // process death immediately after the file rename cannot strand work.
                if (next.pending != current.pending && next.pending.isNotEmpty()) schedule()
                commit(cache.update(next), pairing)
            }
        }
    }

    override suspend fun save(entries: List<Entry>) = edit {
        entries.fold(this) { queue, entry -> queue.save(entry) }
    }

    override suspend fun delete(entry: Entry) = edit { delete(entry) }
    override suspend fun measure(value: Measure) = edit { measure(value) }

    override suspend fun changeWithUndo(before: Entry, after: Entry?): String {
        val token = UUID.randomUUID().toString()
        edit { changeWithUndo(before, after, token, now()) }
        return token
    }

    override suspend fun undo(token: String) = edit { undo(token, now()) }

    override suspend fun favourite(food: Food) = edit {
        check(food.id.isNotBlank() && base.foods.any { it.id == food.id }) { "Refresh Foods and try again." }
        copy(favourites = if (food.id in favourites) favourites - food.id else favourites + food.id)
    }

    override suspend fun discardConflict(index: Int) {
        val problems = state.value.problems
        edit {
            check(problems == state().problems) { "Check the latest conflicts before discarding." }
            discard(index)
        }
    }

    override suspend fun lookup(barcode: String): Food? = onDisk {
        val code = normalizedBarcode(barcode) ?: throw DiaryError("Check the barcode and try again.")
        fun cached(): Food? = local { _, _, current ->
            if (current == null) throw DiaryError(SIGN_IN)
            current.base.foods.firstOrNull { normalizedBarcode(it.barcode) == code }
        }
        cached() ?: sessionOperation {
            cached() ?: json.decodeFromString<LookupResult>(post(json.encodeToString(
                mapOf("action" to "lookup", "barcode" to code),
            ))).food
        }
    }

    /** Caller holds the session mutex. Identify a new grant without replaying edits. */
    internal suspend fun prepareDisconnect(): Pairing? {
        val pairing = credentials.loadForDisconnect() ?: return null
        if (pairing.refreshToken == null) return pairing
        synchronized(DiaryDisk.LOCK) {
            val cache = disk.read()
            if (cache.bound(pairing) != null) {
                if (!cache.blocked) disk.write(cache.copy(blocked = true))
                return pairing
            }
            if (!cache.needsVerification(pairing)) return pairing
        }
        if (pairing.signInRequired || pairing.refreshToken.isBlank()) throw DiaryError(SIGN_IN)
        val fresh = fetchSnapshot(LocalDate.now().toString())
        currentCoroutineContext().ensureActive()
        return synchronized(DiaryDisk.LOCK) {
            // A snapshot can rotate the grant. Pin and revoke the replacement.
            val active = checkNotNull(credentials.loadForDisconnect())
            check(active.baseUrl == pairing.baseUrl && !active.signInRequired) { SIGN_IN }
            disk.write(disk.read().bind(active, fresh, forDisconnect = true))
            active
        }
    }

    override suspend fun disconnect() = onDisk {
        sessionOperation {
            val pairing = prepareDisconnect()
            synchronized(DiaryDisk.LOCK) {
                publish(null, null)
                disk.forget(pairing)
            }
            DiarySyncWorker.cancel(app)
        }
    }

    override suspend fun refresh(date: String) = onDisk {
        sessionOperation {
            val bound = local { cache, pairing, queue ->
                publish(pairing, queue)
                if (cache.blocksRefresh(pairing)) throw DiaryError("Retry disconnect or sign in again in Settings.")
                queue != null
            }
            if (!bound) snapshot(date)
            replay()
            if (bound) snapshot(date)
            refreshDirty()
        }
    }

    private suspend fun fetchSnapshot(date: String): Snapshot {
        val response = post(json.encodeToString(mapOf("action" to "snapshot", "date" to date)))
        val fresh = json.decodeFromString<Snapshot>(response)
        if (fresh.account.isBlank() || fresh.days.none { it.date == date }) {
            throw DiaryError("Nutrition returned an incomplete diary. Retry later.", retry = true)
        }
        return fresh
    }

    private suspend fun snapshot(date: String) {
        val fresh = fetchSnapshot(date)
        local { cache, pairing, current ->
            if (current != null && current.base.account != fresh.account) {
                publish(null, null)
                throw DiaryError(SIGN_IN)
            }
            val bound = cache.bind(pairing, fresh)
            val next = bound.accounts.first().queue
            if ((current == null && next.pending.isNotEmpty()) ||
                next.dirtyDates.any { it !in current?.dirtyDates.orEmpty() }) schedule()
            commit(bound, pairing)
        }
    }

    internal suspend fun syncPending(): Long = onDisk {
        sessionOperation {
            if (local { _, _, current -> current == null }) return@sessionOperation 0L
            val wait = replay()
            refreshDirty()
            wait
        }
    }

    // Each merge durably retires just the dates actually covered by that response.
    private suspend fun refreshDirty() {
        while (true) {
            val date = local { _, _, queue -> queue?.dirtyDates?.firstOrNull() } ?: return
            snapshot(date)
        }
    }

    private fun complete(update: DiaryQueue.() -> DiaryQueue) = local { cache, pairing, current ->
        val queue = current ?: throw DiaryError(SIGN_IN)
        commit(cache.update(queue.update()), pairing)
    }

    private suspend fun replay(): Long {
        while (true) {
            val change = local { cache, pairing, current ->
                val time = now()
                val queue = current?.releaseExpired(time) ?: throw DiaryError(SIGN_IN)
                if (queue != current) commit(cache.update(queue), pairing)
                val next = queue.pending.firstOrNull() ?: return 0L
                val wait = queue.delayBeforeSend(time)
                if (wait > 0) return wait
                check(next.account == queue.base.account && next.entry?.id?.startsWith("local:") != true)
                val started = queue.begin()
                if (started != queue) disk.write(cache.update(started))
                next
            }
            val receipt = try {
                json.decodeFromString<Receipt>(post(json.encodeToString(change)))
            } catch (error: ApiException) {
                if (error is RenewalRejectedException || error.statusCode !in listOf(400, 409)) throw error
                complete { reject(change, checkNotNull(error.statusCode)) }
                continue
            }
            complete { acknowledge(change, receipt) }
        }
    }

    /** Retry exactly once after a 401. A 403 is a diary consent failure, not
     * grounds for revoking the user's independently authorized step uploads. */
    private suspend fun post(payload: String): String {
        try {
            val active = renewal.active()
            return try {
                api.diary(active, payload)
            } catch (error: ApiException) {
                if (error.statusCode != 401) throw error
                api.diary(renewal.active(force = true), payload)
            }
        } catch (error: ApiException) {
            if (error.statusCode in listOf(401, 403) || error is RenewalRejectedException) {
                synchronized(DiaryDisk.LOCK) {
                    publish(null, null)
                    val cache = disk.read()
                    if (cache.bound(credentials.load()) != null) disk.write(cache.copy(blocked = true))
                }
            }
            throw error
        }
    }
}
