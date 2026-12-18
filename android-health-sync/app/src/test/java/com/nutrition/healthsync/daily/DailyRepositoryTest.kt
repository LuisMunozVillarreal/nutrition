package com.nutrition.healthsync.daily

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nutrition.healthsync.TestKeyProvider
import com.nutrition.healthsync.network.HealthSyncApi
import com.nutrition.healthsync.network.HealthSyncJson
import com.nutrition.healthsync.storage.Pairing
import com.nutrition.healthsync.storage.SecurePairingStore
import java.io.IOException
import java.security.Security
import java.time.Instant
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
    private val food = Food(id = "30", name = "Private oats", barcode = "000301")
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

    @Test fun `disconnect wipes private local data and cancels pending uploads`() = runBlocking {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context,
            androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        try {
            val store = DailyRepository(context, api, widget = { widgets++ })
            store.refresh(date)
            store.save(listOf(entry))
            credentials.clear()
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
