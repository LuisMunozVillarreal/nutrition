package com.nutrition.healthsync.sync

import android.content.Context
import android.os.Looper
import android.widget.TextView
import com.nutrition.healthsync.MainActivity
import com.nutrition.healthsync.R
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.nutrition.healthsync.formatLastSync
import java.time.ZoneId
import com.nutrition.healthsync.BuildConfig
import android.view.ViewGroup
import androidx.core.view.descendants
import com.nutrition.healthsync.UploadActivity
import com.nutrition.healthsync.network.ApiException
import java.util.Locale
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
        GarminHealthData.dailySteps = listOf(DailySteps(LocalDate.now(), 123))
        GarminHealthData.stepReads = 0
        GarminHealthData.activityReads = 0
        GarminHealthData.activityRecords = 1
    }

    @After fun cleanup() {
        GarminHealthData.readFailure = null
        store.clear()
        Security.removeProvider("AccountStateTestKeys")
    }

    @Test fun `permissions and privacy describe Garmin as well as steps`() {
        val privacy = context.getString(com.nutrition.healthsync.R.string.privacy_message)
        assertTrue(privacy.contains("Garmin"))
        assertTrue(privacy.contains("active calories"))
        assertTrue(privacy.contains("distance"))
        assertTrue(privacy.contains("Android Keystore"))
        assertEquals("Sync now", context.getString(com.nutrition.healthsync.R.string.button_sync_now))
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
        val receipt = store.load()!!.lastReceipt!!
        assertTrue(receipt.records.isEmpty())
        assertEquals("cycle", receipt.activities.single().type)
        assertFalse(reopenedCyclingLog().contains("No daily step totals were sent"))
    }

    @Test fun `reopened overview distinguishes a no upload attempt from the prior cycling receipt`() = runBlocking {
        GarminHealthData.permissions = HealthConnectDataSource.ACTIVITY_READ_PERMISSIONS
        assertReceiptAfterNoUpload("/api/health-sync/activities/", "1 of 1 acknowledged")
    }

    @Test fun `reopened empty steps receipt keeps its acknowledgement time after a no upload sync`() = runBlocking {
        GarminHealthData.permissions = setOf(HealthConnectDataSource.READ_STEPS)
        GarminHealthData.dailySteps = emptyList()
        assertReceiptAfterNoUpload("/api/health-sync/steps/", "No daily step totals were sent")
    }

    private suspend fun assertReceiptAfterNoUpload(uploadPath: String, expectedContent: String) {
        val calls = mutableListOf<String>()
        val coordinator = coordinator(calls)
        coordinator.syncNow()
        val pairing = store.load()!!
        // Give the prior acknowledgement a visibly different time, without sleeping or changing the clock.
        val prior = pairing.lastReceipt!!.copy(acknowledgedAt = "2026-09-06T12:34:00Z")
        store.save(pairing.copy(lastReceipt = prior))
        GarminHealthData.permissions = HealthConnectDataSource.ACTIVITY_READ_PERMISSIONS
        GarminHealthData.activityRecords = 0
        val attempt = coordinator.syncNow()
        assertEquals(listOf(uploadPath), calls)
        assertEquals(prior, store.load()!!.lastReceipt)

        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val attemptText = screen.get().findViewById<TextView>(R.id.text_last_sync)
            val receiptText = screen.get().findViewById<TextView>(R.id.text_sync_receipt)
            val summaryId = if (prior.stepsAcknowledged) R.id.step_count else R.id.activity_count
            val summary = screen.get().findViewById<TextView>(summaryId)
            val time = formatLastSync(attempt.observedAt.toString(), ZoneId.systemDefault(), Locale.ENGLISH)!!
            val deadline = System.nanoTime() + 5_000_000_000L
            while ((!summary.text.contains(expectedContent) || !attemptText.text.contains(time)) && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertTrue(summary.text.contains(expectedContent))
            assertTrue(attemptText.text.contains(time))
            assertTrue("Ambiguous attempt: ${attemptText.text}; receipt: ${receiptText.text}",
                attemptText.text.contains("No upload sent"))
            val acknowledged = formatLastSync(prior.acknowledgedAt, ZoneId.systemDefault(), Locale.ENGLISH)!!
            val occurrences = Regex(Regex.escape(acknowledged)).findAll(receiptText.text).count()
            assertEquals("Receipt should show $acknowledged once: ${receiptText.text}", 1, occurrences)
        } finally {
            screen.pause().stop().destroy()
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Test fun `combined upload shows persisted steps and cycling on the reopened timeline`() = runBlocking {
        val calls = mutableListOf<String>()
        val result = coordinator(calls).syncNow()
        assertEquals(listOf("/api/health-sync/steps/", "/api/health-sync/activities/"), calls)
        assertEquals(2, result.recordsProcessed)
        assertEquals(123L, store.load()!!.lastReceipt!!.records.single().steps)
        assertEquals(1, store.load()!!.lastReceipt!!.processed)

        val text = reopenedCyclingLog()
        for (detail in listOf("123 steps", "5 SEP 2026", "11:15", "30 min", "300 active kcal", "5.25 km")) {
            assertTrue("Missing $detail in $text", text.contains(detail))
        }
    }

    @Test fun `empty steps and cycling both appear on the reopened timeline`() = runBlocking {
        GarminHealthData.dailySteps = emptyList()
        val calls = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        coordinator(calls, bodies).syncNow()
        assertEquals(listOf("/api/health-sync/steps/", "/api/health-sync/activities/"), calls)
        assertTrue(HealthSyncJson.codec.parseToJsonElement(bodies.first()).jsonObject.getValue("records").jsonArray.isEmpty())
        val text = reopenedCyclingLog()
        assertTrue("Missing empty-step confirmation in $text", text.contains("No daily step totals were sent"))
    }

    private fun reopenedCyclingLog(): String {
        val screen = Robolectric.buildActivity(UploadActivity::class.java).setup()
        try {
            val log = screen.get().findViewById<ViewGroup>(R.id.upload_content)
            fun lines() = log.descendants.filterIsInstance<TextView>().joinToString("\n") { it.text }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!lines().contains("Cycling") && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            val text = lines()
            assertTrue("Missing cycling in $text", text.contains("Cycling"))
            return text
        } finally {
            screen.pause().stop().destroy()
        }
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
        val result = coordinator(calls, bodies).syncNow()
        assertEquals(100, result.recordsProcessed)
        assertEquals(1, result.recordsSkipped)
        val receipt = store.load()!!.lastReceipt!!
        assertEquals(101, receipt.activities.map { it.startTime }.distinct().size)
        assertEquals(List(2) { "/api/health-sync/activities/" }, calls)
        val batches = bodies.map { HealthSyncJson.codec.parseToJsonElement(it).jsonObject["records"]!!.jsonArray }
        assertEquals(listOf(100, 1), batches.map { it.size })
        val records = batches.flatten().map { it.jsonObject }
        assertEquals((1..101).map { "garmin-$it" }.toSet(), records.map { it["source_record_id"]!!.jsonPrimitive.content }.toSet())
        assertEquals(1, records.map { it["observed_at"]!!.jsonPrimitive.content }.toSet().size)
        assertEquals(records.map { it.getValue("start_time").jsonPrimitive.content }, receipt.activities.map { it.startTime })
        val rows = reopenedCyclingLog().lines().filter { it.contains("active kcal") }
        assertEquals(101, rows.size)
        assertTrue(rows.first().contains("5.25 km"))
        assertFalse(rows.last().contains("km"))
    }

    @Test fun `background receipt shows acknowledged prefix when the final chunk fails`() = runBlocking {
        GarminHealthData.permissions += HealthConnectDataSource.READ_IN_BACKGROUND
        GarminHealthData.activityRecords = 101
        val calls = mutableListOf<String>()
        val failure = runCatching { coordinator(calls, failCall = 3).syncNow(requireBackgroundPermission = true) }.exceptionOrNull()
        assertEquals(503, (failure as ApiException).statusCode)
        assertEquals(listOf("/api/health-sync/steps/", "/api/health-sync/activities/", "/api/health-sync/activities/"), calls)
        val text = reopenedCyclingLog()
        assertTrue(text.contains("123 steps"))
        assertEquals(100, text.lines().count { it == "Cycling" })
        assertTrue(text.contains("100 of 101 Garmin activities acknowledged"))
        assertTrue(text.contains("1 Garmin activity skipped"))
    }

    @Test fun `dashboard never calls an acknowledged prefix complete`() = runBlocking {
        GarminHealthData.activityRecords = 101
        assertTrue(runCatching { coordinator(mutableListOf(), failCall = 3).syncNow() }.isFailure)
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val status = screen.get().findViewById<TextView>(R.id.text_status)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (status.text != "Partly synced" && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals("Partly synced", status.text)
            assertEquals("Try again", screen.get().findViewById<TextView>(R.id.btn_sync).text)
            val details = screen.get().findViewById<TextView>(R.id.home_details)
            assertTrue(details.isShown)
            details.performClick()
            assertEquals(UploadActivity::class.java.name, shadowOf(screen.get()).nextStartedActivity.component?.className)
            GarminHealthData.permissions = HealthConnectDataSource.ACTIVITY_READ_PERMISSIONS
            GarminHealthData.activityRecords = 0
            coordinator(mutableListOf()).syncNow()
            awaitTitle(screen.get(), "Nothing sent")
            assertEquals("Sync now", screen.get().findViewById<TextView>(R.id.btn_sync).text)
            assertTrue(screen.get().findViewById<TextView>(R.id.activity_count).text.contains("100 of 101"))
        } finally {
            screen.pause().stop().destroy()
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    private fun awaitTitle(screen: MainActivity, expected: String) {
        val title = screen.findViewById<TextView>(R.id.text_status)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (title.text != expected && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(expected, title.text)
    }

    @Test fun `failed attempt survives recreation and clears after another completion`() = runBlocking {
        coordinator(mutableListOf()).syncNow()
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            awaitTitle(screen.get(), "Sync complete")
            GarminHealthData.readFailure = SyncException("Read failed")
            screen.get().findViewById<TextView>(R.id.btn_sync).performClick()
            awaitTitle(screen.get(), "Sync failed")
            screen.recreate()
            awaitTitle(screen.get(), "Sync failed")
            assertEquals("Read failed", screen.get().findViewById<TextView>(R.id.home_notice).text)
            GarminHealthData.readFailure = null
            coordinator(mutableListOf()).syncNow()
            awaitTitle(screen.get(), "Sync complete")
        } finally {
            screen.pause().stop().destroy()
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Test fun `a specific sync error is never hidden behind the previous partial receipt`() = runBlocking {
        GarminHealthData.activityRecords = 101
        assertTrue(runCatching { coordinator(mutableListOf(), failCall = 3).syncNow() }.isFailure)
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            awaitTitle(screen.get(), "Partly synced")
            val message = "Health data reached Nutrition, but this device could not save the sync receipt"
            GarminHealthData.readFailure = SyncException(message)
            screen.get().findViewById<TextView>(R.id.btn_sync).performClick()
            awaitTitle(screen.get(), "Sync failed")
            assertEquals(message, screen.get().findViewById<TextView>(R.id.home_notice).text)
        } finally {
            screen.pause().stop().destroy()
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Test fun `inconsistent activity acknowledgement does not replace the saved steps`() = runBlocking {
        val calls = mutableListOf<String>()
        val failure = runCatching { coordinator(calls, extraActivityCount = 1).syncNow() }.exceptionOrNull()
        assertTrue(failure is SyncException)
        val receipt = store.load()!!.lastReceipt!!
        assertEquals(123L, receipt.records.single().steps)
        assertTrue(receipt.activities.isEmpty())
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
        failCall: Int? = null,
        extraActivityCount: Int = 0,
    ): SyncCoordinator {
        val api = HealthSyncApi(OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            val reject = rejectFirstUpload && !path.endsWith("/token/") && path !in calls
            calls.add(path)
            bodies.add(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8())
            val stepResults = if (path.endsWith("/steps/")) {
                HealthSyncJson.codec.parseToJsonElement(bodies.last()).jsonObject.getValue("records").jsonArray.map {
                    """{"date":${it.jsonObject.getValue("date")},"status":"created"}"""
                }
            } else null
            val records = stepResults?.joinToString(prefix = """, "records":[""", postfix = "]") ?: ""
            val count = if (path.endsWith("/activities/")) {
                HealthSyncJson.codec.parseToJsonElement(bodies.last()).jsonObject.getValue("records").jsonArray.size + extraActivityCount
            } else stepResults?.size ?: 0
            val skipped = if (count == 100) 1 else 0
            val body = if (path.endsWith("/token/")) {
                val replacement = HealthSyncJson.codec.parseToJsonElement(bodies.last()).jsonObject.getValue("next_refresh_token")
                """{"access_token":"nhs_test","refresh_token":$replacement,"expires_in":900,"token_type":"Bearer","scope":"health-sync:steps"}"""
            } else """{"summary":{"created":${count - skipped},"updated":0,"unchanged":0,"skipped":$skipped}$records}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (reject) 401 else if (calls.size == failCall) 503 else 200).message("Response").body(body.toResponseBody()).build()
        }.build())
        return SyncCoordinator(context).also {
            it.javaClass.getDeclaredField("api").apply { isAccessible = true }.set(it, api)
        }
    }
}

/** Substitute the OS provider only, retaining HTTP, coordination and encrypted storage. */
@Implements(HealthConnectDataSource::class, isInAndroidSdk = false)
class GarminHealthData {
    @Implementation fun availability() = androidx.health.connect.client.HealthConnectClient.SDK_AVAILABLE
    @Implementation fun supportsBackgroundRead() = false
    @Implementation fun isAvailable() = true
    @Implementation fun grantedPermissions(continuation: Continuation<Set<String>>): Any = permissions
    @Implementation fun readDailySteps(lookbackDays: Long, continuation: Continuation<List<DailySteps>>): Any {
        stepReads++
        readFailure?.let { throw it }
        check(HealthConnectDataSource.READ_STEPS in permissions)
        return dailySteps
    }
    @Implementation fun readGarminActivities(lookbackDays: Long, continuation: Continuation<List<HealthActivity>>): Any {
        activityReads++
        check(permissions.containsAll(HealthConnectDataSource.ACTIVITY_READ_PERMISSIONS))
        val now = Instant.parse("2026-09-05T10:15:00Z")
        return (1..activityRecords).map { index ->
            HealthActivity("garmin-$index", now, now.minusSeconds(index * 3600L), now.minusSeconds(index * 3600L - 1800), "cycle", 300, if (index == 101) null else 5.25, ZoneOffset.ofHours(2), ZoneOffset.ofHours(2), observedAt = now)
        }
    }
    companion object {
        var readFailure: SyncException? = null
        var permissions = emptySet<String>()
        var dailySteps = emptyList<DailySteps>()
        var stepReads = 0
        var activityReads = 0
        var activityRecords = 1
    }
}
