package com.nutrition.healthsync.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nutrition.healthsync.BuildConfig
import com.nutrition.healthsync.TestKeyProvider
import com.nutrition.healthsync.domain.DailySteps
import com.nutrition.healthsync.domain.HealthActivity
import com.nutrition.healthsync.health.HealthConnectDataSource
import com.nutrition.healthsync.network.HealthSyncApi
import com.nutrition.healthsync.network.HealthSyncJson
import com.nutrition.healthsync.storage.Pairing
import com.nutrition.healthsync.storage.SecurePairingStore
import java.security.Security
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.coroutines.Continuation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.Buffer
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [GarminHealthData::class], instrumentedPackages = ["com.nutrition.healthsync.health"])
class GarminSyncIntegrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var store: SecurePairingStore

    @Before fun setup() {
        Security.addProvider(TestKeyProvider())
        store = SecurePairingStore(context)
        store.clear()
        store.save(Pairing("https://example.com", "valid-access"))
        GarminHealthData.permissions = HealthConnectDataSource.REQUIRED_READ_PERMISSIONS
        GarminHealthData.stepReads = 0
        GarminHealthData.activityReads = 0
        GarminHealthData.activityRecords = 1
    }

    @After fun cleanup() {
        store.clear()
        Security.removeProvider("AccountStateTestKeys")
    }

    @Test fun `permissions and privacy describe Garmin as well as steps`() {
        val privacy = context.getString(com.nutrition.healthsync.R.string.privacy_message)
        assertTrue(privacy.contains("Garmin"))
        assertTrue(privacy.contains("active calories"))
        assertTrue(privacy.contains("distance"))
        assertTrue(privacy.contains("Android Keystore"))
        assertEquals("Sync health data", context.getString(com.nutrition.healthsync.R.string.button_sync_now))
        assertTrue(context.getString(com.nutrition.healthsync.R.string.button_steps_permission).contains("activities"))
    }

    @Test fun `activity only permission uploads Garmin without reading steps`() = runBlocking {
        GarminHealthData.permissions = HealthConnectDataSource.ACTIVITY_READ_PERMISSIONS
        val calls = mutableListOf<String>()
        val result = coordinator(calls).syncNow()
        assertEquals(listOf("/api/health-sync/activities/"), calls)
        assertEquals(1, result.recordsProcessed)
        assertEquals(0, GarminHealthData.stepReads)
        assertEquals(1, GarminHealthData.activityReads)
        assertNull(store.load()!!.lastReceipt)
    }

    @Test fun `combined upload preserves the acknowledged daily step receipt`() = runBlocking {
        val calls = mutableListOf<String>()
        val result = coordinator(calls).syncNow()
        assertEquals(listOf("/api/health-sync/steps/", "/api/health-sync/activities/"), calls)
        assertEquals(2, result.recordsProcessed)
        assertEquals(123L, store.load()!!.lastReceipt!!.records.single().steps)
        assertEquals(1, store.load()!!.lastReceipt!!.processed)
    }

    @Test fun `existing step only users retain sync and receipts`() = runBlocking {
        GarminHealthData.permissions = setOf(HealthConnectDataSource.READ_STEPS)
        val calls = mutableListOf<String>()
        assertEquals(1, coordinator(calls).syncNow().recordsProcessed)
        assertEquals(listOf("/api/health-sync/steps/"), calls)
        assertEquals(0, GarminHealthData.activityReads)
        assertEquals(123L, store.load()!!.lastReceipt!!.records.single().steps)
    }

    @Test fun `activity chunks preserve all identities and the original observation`() = runBlocking {
        GarminHealthData.permissions = HealthConnectDataSource.ACTIVITY_READ_PERMISSIONS
        GarminHealthData.activityRecords = 101
        val calls = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        coordinator(calls, bodies).syncNow()
        assertEquals(List(2) { "/api/health-sync/activities/" }, calls)
        val batches = bodies.map { HealthSyncJson.codec.parseToJsonElement(it).jsonObject["records"]!!.jsonArray }
        assertEquals(listOf(100, 1), batches.map { it.size })
        val records = batches.flatten().map { it.jsonObject }
        assertEquals((1..101).map { "garmin-$it" }.toSet(), records.map { it["source_record_id"]!!.jsonPrimitive.content }.toSet())
        assertEquals(1, records.map { it["observed_at"]!!.jsonPrimitive.content }.toSet().size)
    }

    @Test fun `steps and activities send the current build before and after renewal`() = runBlocking {
        store.save(store.load()!!.copy(refreshToken = "r".repeat(43), accessExpiresAt = Instant.now().epochSecond + 900))
        val calls = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        coordinator(calls, bodies, rejectFirstUpload = true).syncNow()

        val steps = "/api/health-sync/steps/"
        val activities = "/api/health-sync/activities/"
        val token = "/api/health-sync/token/"
        assertEquals(listOf(steps, token, steps, activities, token, activities), calls)
        assertTrue(BuildConfig.VERSION_CODE > 0)
        for ((path, body) in calls.zip(bodies)) {
            if (path == token) continue
            val upload = HealthSyncJson.codec.parseToJsonElement(body).jsonObject
            assertEquals(path, JsonPrimitive(BuildConfig.VERSION_NAME), upload["client_version"])
            assertEquals(path, JsonPrimitive(BuildConfig.VERSION_CODE), upload["client_build"])
        }
    }

    private fun coordinator(
        calls: MutableList<String>,
        bodies: MutableList<String> = mutableListOf(),
        rejectFirstUpload: Boolean = false,
    ): SyncCoordinator {
        val api = HealthSyncApi(OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            val reject = rejectFirstUpload && !path.endsWith("/token/") && path !in calls
            calls.add(path)
            bodies.add(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8())
            val records = if (path.endsWith("/steps/")) {
                """, "records":[{"date":"${LocalDate.now()}","status":"created"}]"""
            } else ""
            val body = if (path.endsWith("/token/")) {
                val replacement = HealthSyncJson.codec.parseToJsonElement(bodies.last()).jsonObject.getValue("next_refresh_token")
                """{"access_token":"nhs_test","refresh_token":$replacement,"expires_in":900,"token_type":"Bearer","scope":"health-sync:steps"}"""
            } else """{"summary":{"created":1,"updated":0,"unchanged":0,"skipped":0}$records}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (reject) 401 else 200).message("Response").body(body.toResponseBody()).build()
        }.build())
        return SyncCoordinator(context).also {
            it.javaClass.getDeclaredField("api").apply { isAccessible = true }.set(it, api)
        }
    }
}

/** Substitute the OS provider only, retaining HTTP, coordination and encrypted storage. */
@Implements(HealthConnectDataSource::class, isInAndroidSdk = false)
class GarminHealthData {
    @Implementation fun isAvailable() = true
    @Implementation fun grantedPermissions(continuation: Continuation<Set<String>>): Any = permissions
    @Implementation fun readDailySteps(lookbackDays: Long, continuation: Continuation<List<DailySteps>>): Any {
        stepReads++
        check(HealthConnectDataSource.READ_STEPS in permissions)
        return listOf(DailySteps(LocalDate.now(), 123))
    }
    @Implementation fun readGarminActivities(lookbackDays: Long, continuation: Continuation<List<HealthActivity>>): Any {
        activityReads++
        check(permissions.containsAll(HealthConnectDataSource.ACTIVITY_READ_PERMISSIONS))
        val now = Instant.now()
        return (1..activityRecords).map { index ->
            HealthActivity("garmin-$index", now, now.minusSeconds(index * 3600L), now.minusSeconds(index * 3600L - 1800), "run", 300, 5.0, ZoneOffset.UTC, ZoneOffset.UTC, observedAt = now)
        }
    }
    companion object {
        var permissions = emptySet<String>()
        var stepReads = 0
        var activityReads = 0
        var activityRecords = 1
    }
}
