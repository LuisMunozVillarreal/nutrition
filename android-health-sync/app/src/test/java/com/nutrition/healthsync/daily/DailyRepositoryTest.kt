package com.nutrition.healthsync.daily

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nutrition.healthsync.TestKeyProvider
import com.nutrition.healthsync.network.HealthSyncApi
import com.nutrition.healthsync.network.HealthSyncJson
import com.nutrition.healthsync.storage.Pairing
import com.nutrition.healthsync.storage.SecurePairingStore
import com.nutrition.healthsync.sync.SyncCoordinator
import com.nutrition.healthsync.sync.sessionOperation
import java.io.IOException
import java.security.Security
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DailyRepositoryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val credentials = SecurePairingStore(context)
    private val pairing = Pairing("https://example.com", "nhs_access", refreshToken = "r".repeat(43),
        accessExpiresAt = Instant.now().epochSecond + 600)
    private val json = HealthSyncJson.codec
    private val date = "2026-12-18"
    private val food = Food(id = "30", name = "Private oats", barcode = "0036000291452")
    private val entry = Entry(date = date, meal = "breakfast", food = food)
    private var snapshot = Snapshot("7", listOf(food), listOf(Day(date)))
    private var serve: (JsonObject) -> Pair<Int, String> = { 200 to json.encodeToString(snapshot) }
    private val calls = mutableListOf<JsonObject>()
    private var scheduled = 0
    private var widgets = 0
    private val api = HealthSyncApi(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val body = json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
        calls += body
        val (status, result) = serve(body)
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
            .message("Response").body(result.toResponseBody()).build()
    }.build())

    private fun repository() = DailyRepository(context, api, { scheduled++ }, { widgets++ })

    @Before fun before() {
        Security.addProvider(TestKeyProvider())
        credentials.save(pairing)
    }

    @After fun after() {
        credentials.clear()
        Security.removeProvider("AccountStateTestKeys")
    }

    @Test fun `encrypted queue reopens offline and is invisible to another sign in until verified`() = runBlocking {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        repo.favourite(food)
        assertTrue(scheduled > 0)
        assertTrue(widgets > 0)
        val disk = context.noBackupFilesDir.listFiles()!!.filter { it.name.startsWith("diary") }
        assertTrue(disk.isNotEmpty())
        assertFalse(disk.any { it.readText().contains(food.name) })
        serve = { throw IOException() }
        val restored = repository()
        assertTrue(runCatching { restored.refresh(date) }.exceptionOrNull() is IllegalStateException)
        assertEquals(repo.state.value, restored.state.value)
        assertEquals(food, restored.lookup(food.barcode))
        assertEquals(food, restored.lookup("00036000291452"))
        credentials.save(pairing.copy(refreshToken = "b".repeat(43)))
        assertTrue(runCatching { restored.refresh(date) }.isFailure)
        assertEquals(DiaryState(), restored.state.value)
        assertTrue(runCatching { restored.save(listOf(entry)) }.isFailure)
        snapshot = Snapshot("8", days = listOf(Day(date)))
        serve = { 200 to json.encodeToString(snapshot) }
        restored.refresh(date)
        assertEquals(snapshot, restored.state.value.snapshot)
        assertEquals(0, restored.state.value.pending)
        assertTrue(restored.state.value.favourites.isEmpty())
        assertEquals("snapshot", calls.last().getValue("action").jsonPrimitive.content)
    }

    @Test fun `a renewal rejection cannot be mistaken for a bad meal and consent denial keeps the queue private`() = runBlocking {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        serve = { if (it["grant_type"] != null) 400 to "{}" else 401 to "{}" }
        assertTrue(runCatching { repo.refresh(date) }.isFailure)
        assertTrue(credentials.load()!!.signInRequired)
        assertEquals(DiaryState(), repo.state.value)
        credentials.save(pairing.copy(refreshToken = "z".repeat(43)))
        serve = { 403 to "{}" }
        val denial = runCatching { repo.refresh(date) }.exceptionOrNull()
        assertTrue(denial is IllegalStateException && denial.message!!.contains("Sign in"))
        assertEquals(DiaryState(), repo.state.value)
        credentials.save(pairing.copy(refreshToken = "y".repeat(43)))
        serve = { if (it["entry"] != null) 503 to "{}" else 200 to json.encodeToString(snapshot) }
        assertTrue(runCatching { repo.refresh(date) }.isFailure)
        assertEquals(1, repo.state.value.pending)
        assertTrue(repo.state.value.problems.isEmpty())
    }

    @Test fun `a duplicate retry after token rotation preserves the exact mutation and survives restart`() = runBlocking {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        serve = { body ->
            when {
                body["grant_type"] != null -> 200 to """{"access_token":"nhs_renewed","refresh_token":${body["next_refresh_token"]},"expires_in":900,"token_type":"Bearer","scope":"health-sync:steps"}"""
                body["entry"] == null -> 200 to json.encodeToString(snapshot)
                credentials.load()!!.token == pairing.token -> 401 to "{}"
                else -> throw IOException()
            }
        }
        assertTrue(runCatching { repo.refresh(date) }.isFailure)
        assertEquals("nhs_renewed", credentials.load()!!.token)
        val restored = repository()
        serve = { body ->
            if (body["entry"] != null) {
                snapshot = snapshot.copy(days = listOf(Day(date, entries = listOf(entry.copy(id = "21", revision = "v1")))))
                200 to """{"id":"21","revision":"v1"}"""
            } else 200 to json.encodeToString(snapshot)
        }
        restored.refresh(date)
        val sent = calls.filter { it["entry"] != null }
        assertEquals(3, sent.size)
        assertEquals(1, sent.distinct().size)
        val payload = sent.first()
        assertEquals(setOf("action", "account", "entry", "requestId"), payload.keys)
        assertEquals("7", payload.getValue("account").jsonPrimitive.content)
        assertEquals("", payload.getValue("entry").jsonObject.getValue("id").jsonPrimitive.content)
        assertFalse(payload.getValue("entry").jsonObject.getValue("quantity").jsonPrimitive.isString)
        assertEquals(0, restored.state.value.pending)
        assertEquals(snapshot, restored.state.value.snapshot)
    }

    @Test fun `undo holds edits and deletes through restart without recreating or rounding a meal`() = runBlocking {
        val saved = entry.copy(id = "42", revision = "r1", quantity = 1.3,
            food = food.copy(id = "", kcal = 11.0 / 1.3, serving = "Historical portion"))
        snapshot = snapshot.copy(days = listOf(Day(date, 1800.0, entries = listOf(saved))))
        val repo = repository()
        repo.refresh(date)
        val token = repo.changeWithUndo(saved, saved.copy(quantity = 2.0))
        assertTrue(scheduled > 0)
        assertEquals(2.0, repo.state.value.snapshot.days.single().entries.single().quantity, 0.0)
        val restarted = repository()
        restarted.refresh(date)
        assertTrue(calls.none { it["entry"] != null })
        restarted.undo(token)
        assertEquals(snapshot, restarted.state.value.snapshot)
        assertTrue(runCatching { restarted.undo(token) }.isFailure)
        val delete = restarted.changeWithUndo(saved, null)
        restarted.syncPending()
        assertTrue(restarted.state.value.snapshot.days.single().entries.isEmpty())
        restarted.save(listOf(entry))
        restarted.undo(delete)
        assertEquals(saved, restarted.state.value.snapshot.days.single().entries.first())
        assertEquals(1, restarted.state.value.pending)
        assertTrue(calls.none { it["entry"] != null })
    }

    @Test fun `expired delete replays once after restart and rejected delete cannot undo as a create`() = runBlocking {
        var time = 100L
        fun open() = DailyRepository(context, api, { scheduled++ }, { widgets++ }, now = { time })
        val saved = entry.copy(id = "6", revision = "r1", quantity = 1.3)
        snapshot = snapshot.copy(days = listOf(Day(date, 1800.0, entries = listOf(saved))))
        val repo = open()
        repo.refresh(date)
        val token = repo.changeWithUndo(saved, null)
        val reopened = open()
        time += 4000
        assertEquals(6000L, reopened.syncPending())
        assertTrue(calls.none { it["entry"] != null })
        time += 6000
        serve = { if (it["entry"] != null) 409 to "{}" else 200 to json.encodeToString(snapshot) }
        assertEquals(0L, reopened.syncPending())
        assertTrue(runCatching { reopened.undo(token) }.isFailure)
        assertEquals(1, reopened.state.value.problems.size)
        reopened.discardConflict(0)
        reopened.syncPending()
        assertEquals(snapshot, reopened.state.value.snapshot)
        val change = calls.single { it["entry"] != null }
        assertEquals("delete", change.getValue("action").jsonPrimitive.content)
        assertEquals(saved, json.decodeFromString<Entry>(change.getValue("entry").toString()))
    }

    @Test fun `undo during ID assignment removes only the dependent delete`() = runBlocking {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        val draft = repo.state.value.snapshot.days.single().entries.single()
        val saved = entry.copy(id = "55", revision = "confirmed")
        var token = ""
        serve = { body ->
            if (body["entry"] != null) {
                check(body.getValue("action").jsonPrimitive.content == "save")
                token = runBlocking { repo.changeWithUndo(draft, null) }
                snapshot = snapshot.copy(days = listOf(Day(date, entries = listOf(saved))))
                200 to json.encodeToString(Receipt(saved.id, saved.revision))
            } else 200 to json.encodeToString(snapshot)
        }
        repo.syncPending()
        assertTrue(repo.state.value.snapshot.days.single().entries.isEmpty())
        repo.undo(token)
        repo.syncPending()
        assertEquals(1, calls.count { it["entry"] != null })
        assertEquals(snapshot, repo.state.value.snapshot)
        assertEquals(0, repo.state.value.pending)
    }

    @Test fun `new work remains scheduled if a save races the end of a running worker`() {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context,
            androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        try {
            val manager = androidx.work.WorkManager.getInstance(context)
            DiarySyncWorker.schedule(context)
            DiarySyncWorker.schedule(context)
            val work = runBlocking { manager.getWorkInfosForUniqueWorkFlow(DiarySyncWorker.NAME).first() }
            assertEquals(2, work.size)
            assertTrue(work.all { it.constraints.requiredNetworkType == androidx.work.NetworkType.CONNECTED })
            assertTrue(work.any { it.state == androidx.work.WorkInfo.State.BLOCKED })
            DiarySyncWorker.cancel(context)
            assertTrue(runBlocking { manager.getWorkInfosForUniqueWorkFlow(DiarySyncWorker.NAME).first() }.all { it.state.isFinished })
        } finally {
            androidx.work.testing.WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Test fun `reauthorizing the same account restores retry work even if the next upload fails`() = runBlocking {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        scheduled = 0
        credentials.save(pairing.copy(refreshToken = "s".repeat(43)))
        serve = { if (it["entry"] != null) 503 to "{}" else 200 to json.encodeToString(snapshot) }
        assertTrue(runCatching { repo.refresh(date) }.isFailure)
        assertEquals(1, repo.state.value.pending)
        assertTrue(scheduled > 0)
    }

    @Test fun `a second server with the same account number never receives the first diary`() = runBlocking {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        credentials.save(pairing.copy(baseUrl = "https://other.example.com"))
        snapshot = Snapshot("7", days = listOf(Day(date)))
        repo.refresh(date)
        assertTrue(calls.none { it["entry"] != null })
        assertEquals(0, repo.state.value.pending)
        assertEquals(snapshot, repo.state.value.snapshot)
        assertEquals("https://other.example.com|7", repo.state.value.ownerKey)
    }

    @Test fun `a local edit during upload is not lost and conflicts do not block measurements`() = runBlocking {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        val uploading = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val measure = Measure(date, 73.5, 19.0)
        serve = { body ->
            when (body.getValue("action").jsonPrimitive.content) {
                "save" -> {
                    uploading.countDown()
                    check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    409 to "{}"
                }
                "measure" -> {
                    snapshot = snapshot.copy(measurements = listOf(measure))
                    200 to """{"id":"10","revision":"v1"}"""
                }
                else -> 200 to json.encodeToString(snapshot)
            }
        }
        val sync = async(kotlinx.coroutines.Dispatchers.IO) { repo.syncPending() }
        try {
            assertTrue(uploading.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val draft = repo.state.value.snapshot.days.single().entries.single()
            repo.save(listOf(draft.copy(quantity = 3.0)))
            repo.measure(measure)
        } finally {
            release.countDown()
        }
        sync.await()
        val reopened = repository()
        reopened.refresh(date)
        assertEquals(0, reopened.state.value.pending)
        assertEquals(listOf(measure), reopened.state.value.snapshot.measurements)
        assertEquals(3.0, reopened.state.value.snapshot.days.single().entries.single().quantity, 0.0)
        assertEquals(1, reopened.state.value.problems.size)
        reopened.discardConflict(0)
        assertEquals(snapshot, reopened.state.value.snapshot)
        assertEquals(1, calls.count { it["entry"] != null })
        assertEquals(1, calls.count { it["measurement"] != null })
    }

    @Test fun `retry after last receipt refreshes all uncovered days including the move origin once`() = runBlocking {
        val saved = entry.copy(id = "15", revision = "old")
        val destination = "2026-09-01"
        val third = "2026-11-05"
        snapshot = snapshot.copy(days = listOf(Day(date, 1800.0, entries = listOf(saved))))
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(saved.copy(date = destination), entry.copy(date = third)))
        val requested = mutableListOf<String>()
        var fail = true
        serve = { body ->
            if (body["entry"] != null) {
                val id = body.getValue("entry").jsonObject.getValue("id").jsonPrimitive.content.ifEmpty { "16" }
                200 to json.encodeToString(Receipt(id, "new"))
            } else {
                val target = body.getValue("date").jsonPrimitive.content
                if (fail) throw IOException()
                requested += target
                val days = if (target == date) listOf(Day(date, 1700.0)) else listOf(
                    Day(destination, 1900.0, entries = listOf(saved.copy(date = destination, revision = "new"))),
                    Day(third, 2000.0, entries = listOf(entry.copy(date = third, id = "16", revision = "new"))),
                )
                200 to json.encodeToString(snapshot.copy(days = days))
            }
        }
        assertTrue((runCatching { repo.syncPending() }.exceptionOrNull() as DiaryError).retry)
        assertEquals(0, repo.state.value.pending)
        assertTrue(repo.state.value.snapshot.days.all { it.goal == null })
        fail = false
        val restored = repository()
        restored.syncPending()
        restored.syncPending()
        assertEquals(2, requested.size)
        assertTrue(date in requested)
        assertEquals(2, calls.count { it["entry"] != null })
        assertTrue(restored.state.value.snapshot.days.all { it.goal != null })
    }

    @Test fun `temporary keystore failure retries the worker without losing edits`() = runBlocking {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        Security.removeProvider("AccountStateTestKeys")
        val failure = try {
            runCatching { repo.syncPending() }.exceptionOrNull()
        } finally {
            Security.addProvider(TestKeyProvider())
        }
        assertTrue(failure is DiaryError && failure.retry)
        assertEquals(DiaryState(), repo.state.value)
        serve = { throw IOException() }
        runCatching { repo.refresh(date) }
        assertEquals(1, repo.state.value.pending)
    }

    private fun coordinator() = SyncCoordinator(context).also {
        it.javaClass.getDeclaredField("api").apply { isAccessible = true }.set(it, api)
    }

    private fun withWork(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context,
            androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        try {
            runBlocking(block = block)
        } finally {
            androidx.work.testing.WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    private fun identity(body: JsonObject, account: String = snapshot.account): Pair<Int, String> {
        assertEquals("snapshot", body.getValue("action").jsonPrimitive.content)
        val day = Day(body.getValue("date").jsonPrimitive.content)
        return 200 to json.encodeToString(Snapshot(account, days = listOf(day)))
    }

    @Test fun `Settings disconnect after reauthorization discards only the verified archive without replay`() = withWork {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        credentials.save(pairing.copy(baseUrl = "https://other.example.com", refreshToken = "b".repeat(43)))
        repo.refresh(date)
        repo.save(listOf(entry.copy(quantity = 2.0)))
        credentials.save(pairing.copy(refreshToken = "c".repeat(43)))
        serve = { identity(it, "8") }
        repo.refresh(date)
        repo.save(listOf(entry.copy(quantity = 3.0)))
        val retained = DiaryDisk(context).read().accounts.take(2)

        credentials.save(pairing.copy(refreshToken = "d".repeat(43)))
        calls.clear()
        serve = { if (it["refresh_token"] != null) 200 to "{}" else identity(it) }
        coordinator().disconnect()
        assertNull(credentials.load())
        assertEquals(retained, DiaryDisk(context).read().accounts)
        assertEquals(listOf("snapshot", null), calls.map { it["action"]?.jsonPrimitive?.content })
        assertEquals("d".repeat(43), calls.last().getValue("refresh_token").jsonPrimitive.content)
        assertTrue(androidx.work.WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(DiarySyncWorker.NAME)
            .first().isEmpty())

        credentials.save(pairing.copy(refreshToken = "e".repeat(43)))
        repository().refresh(date)
        assertTrue(calls.none { it["entry"] != null })
    }

    @Test fun `verification rotates a stale grant and keeps edits blocked through a failed revoke and retry`() = withWork {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        val saved = DiaryDisk(context).read().accounts
        credentials.save(pairing.copy(refreshToken = "f".repeat(43), accessExpiresAt = 0))
        calls.clear()
        serve = { body ->
            when {
                body["grant_type"] != null -> 200 to """{"access_token":"nhs_renewed","refresh_token":${body["next_refresh_token"]},"expires_in":900,"token_type":"Bearer","scope":"health-sync:steps"}"""
                body["refresh_token"] != null -> 503 to "{}"
                else -> identity(body)
            }
        }
        assertTrue(runCatching { coordinator().disconnect() }.isFailure)
        val active = credentials.load()!!
        assertEquals("nhs_renewed", active.token)
        assertEquals(active.refreshToken, calls.last().getValue("refresh_token").jsonPrimitive.content)
        val cache = DiaryDisk(context).read()
        assertEquals(saved, cache.accounts)
        assertNull(cache.current(active))
        assertNotNull(cache.bound(active))
        calls.clear()
        assertRefreshBlocked(repository())
        assertEquals(cache, DiaryDisk(context).read())
        serve = { 200 to "{}" }
        coordinator().disconnect()
        assertEquals(active.refreshToken, calls.single().getValue("refresh_token").jsonPrimitive.content)
        assertTrue(DiaryDisk(context).read().accounts.isEmpty())
        assertNull(credentials.load())
    }

    private suspend fun assertRefreshBlocked(repo: DailyRepository) {
        val before = scheduled
        serve = { body ->
            if (body["entry"] != null) 200 to """{"id":"21","revision":"v1"}""" else identity(body)
        }
        assertEquals(0L, repo.syncPending())
        val failure = runCatching { repo.refresh(date) }.exceptionOrNull()
        assertEquals(emptyList<String>(), calls.map { it.getValue("action").jsonPrimitive.content })
        assertTrue(failure is DiaryError && !failure.retry)
        assertEquals(DiaryState(), repo.state.value)
        assertEquals(before, scheduled)
    }

    @Test fun `failed revoke blocks normal refresh of an already bound grant but not a new login`() = withWork {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        val saved = DiaryDisk(context).read().accounts.single()
        calls.clear()
        serve = { 503 to "{}" }
        // Settings, the activity and the widget share the same in-memory diary.
        val shared = Class.forName("com.nutrition.healthsync.daily.DailySessionKt")
            .getDeclaredField("repository").apply { isAccessible = true }
        val previous = shared.get(null)
        try {
            shared.set(null, repo)
            assertTrue(runCatching { coordinator().disconnect() }.isFailure)
            assertEquals(DiaryState(), diary(context).state.value)
            assertEquals(pairing.refreshToken, calls.single().getValue("refresh_token").jsonPrimitive.content)
            calls.clear()
            assertRefreshBlocked(repo)
        } finally {
            shared.set(null, previous)
        }
        assertEquals(pairing, credentials.load())
        assertEquals(saved.queue, DiaryDisk(context).read().bound(pairing))

        credentials.save(pairing.copy(refreshToken = "g".repeat(43)))
        serve = { identity(it, "8") }
        repo.refresh(date)
        assertEquals("8", repo.state.value.snapshot.account)
        assertEquals(0, repo.state.value.pending)
        assertEquals(saved, DiaryDisk(context).read().accounts.last())
    }

    @Test fun `legacy pairing and unrelated accounts cannot wipe a previous diary`() = withWork {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        val saved = DiaryDisk(context).read().accounts
        calls.clear()
        credentials.save(pairing.copy(refreshToken = null))
        coordinator().disconnect()
        assertNull(credentials.load())
        assertTrue(calls.isEmpty())
        assertEquals(saved, DiaryDisk(context).read().accounts)

        credentials.save(pairing.copy(refreshToken = "f".repeat(43)))
        serve = { if (it["refresh_token"] != null) 200 to "{}" else identity(it, "8") }
        coordinator().disconnect()
        assertNull(credentials.load())
        assertEquals(saved, DiaryDisk(context).read().accounts)
    }

    @Test fun `unverified diary never allows revoke or local disconnect`() = withWork {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        val archive = DiaryDisk(context).read()
        val grant = pairing.copy(refreshToken = "f".repeat(43))
        credentials.save(grant)
        calls.clear()
        for (response in listOf(403 to "{}", 503 to "{}", 200 to "{}", 200 to """{"account":"7"}""")) {
            serve = { response }
            assertTrue(runCatching { coordinator().disconnect() }.isFailure)
            assertTrue(runCatching { repository().disconnect() }.isFailure)
            assertEquals(grant, credentials.load())
            assertEquals(archive, DiaryDisk(context).read())
        }
        assertTrue(calls.isNotEmpty() && calls.all { it["action"]?.jsonPrimitive?.content == "snapshot" })
        calls.clear()
        credentials.save(grant.copy(signInRequired = true))
        assertTrue(runCatching { coordinator().disconnect() }.isFailure)
        assertTrue(calls.isEmpty())
        assertEquals(archive, DiaryDisk(context).read())
    }

    @Test fun `cancelled identity check cannot revoke or bind the new grant`() = withWork {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        val archive = DiaryDisk(context).read()
        val grant = pairing.copy(refreshToken = "f".repeat(43))
        credentials.save(grant)
        calls.clear()
        val checking = CountDownLatch(1)
        val release = CountDownLatch(1)
        serve = { body ->
            if (body["action"] != null) {
                checking.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                identity(body)
            } else 200 to "{}"
        }
        val disconnect = async(Dispatchers.IO) { coordinator().disconnect() }
        try {
            assertTrue(checking.await(10, TimeUnit.SECONDS))
            disconnect.cancel()
        } finally {
            release.countDown()
        }
        disconnect.join()
        assertEquals(listOf("snapshot"), calls.map { it["action"]?.jsonPrimitive?.content })
        assertEquals(grant, credentials.load())
        assertEquals(archive, DiaryDisk(context).read())
    }

    @Test fun `cancelling Settings during revoke clears only the denied account before the next session`() = runBlocking {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context,
            androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        val release = CountDownLatch(1)
        try {
            val repo = repository()
            repo.refresh(date)
            repo.save(listOf(entry))
            val archived = DiaryDisk(context).read().accounts.single()
            credentials.save(pairing.copy(baseUrl = "https://other.example.com", refreshToken = "b".repeat(43)))
            repo.refresh(date)
            repo.save(listOf(entry.copy(quantity = 2.0)))
            serve = { 403 to "{}" }
            assertTrue(runCatching { repo.refresh(date) }.isFailure)
            assertEquals(2, DiaryDisk(context).read().accounts.size)
            DiarySyncWorker.schedule(context)
            val revoking = CountDownLatch(1)
            serve = {
                revoking.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                200 to "{}"
            }
            val disconnect = async(Dispatchers.IO) { coordinator().disconnect() }
            assertTrue(revoking.await(10, TimeUnit.SECONDS))
            disconnect.cancel()
            val next = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                sessionOperation { credentials.load() to DiaryDisk(context).read() }
            }
            assertFalse(next.isCompleted)
            release.countDown()
            disconnect.join()
            val (credential, cache) = next.await()
            assertNull(credential)
            assertEquals(listOf(archived), cache.accounts)
            assertNull(cache.current(pairing))
            assertTrue(androidx.work.WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(DiarySyncWorker.NAME)
                .first().all { it.state.isFinished })
        } finally {
            release.countDown()
            androidx.work.testing.WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Test fun `a failed local wipe never clears credentials`() = runBlocking {
        val repo = repository()
        repo.refresh(date)
        repo.save(listOf(entry))
        val diary = java.io.File(context.noBackupFilesDir, "diary-v1")
        diary.writeBytes(byteArrayOf(1))
        calls.clear()
        serve = { 200 to "{}" }
        assertTrue(runCatching { coordinator().disconnect() }.isFailure)
        assertTrue(calls.isEmpty())
        assertEquals(pairing, credentials.load())
        assertTrue(diary.exists())
    }

    @Test fun `disconnect wipes private local data and cancels pending uploads`() = runBlocking {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context,
            androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        try {
            val store = DailyRepository(context, api, widget = { widgets++ })
            store.refresh(date)
            store.save(listOf(entry))
            store.disconnect()
            assertEquals(DiaryState(), store.state.value)
            assertTrue(context.noBackupFilesDir.listFiles()!!.none { it.name.startsWith("diary") })
            val work = androidx.work.WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkFlow(DiarySyncWorker.NAME).first()
            assertTrue(work.isNotEmpty() && work.all { it.state.isFinished })
        } finally {
            androidx.work.testing.WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }
}
