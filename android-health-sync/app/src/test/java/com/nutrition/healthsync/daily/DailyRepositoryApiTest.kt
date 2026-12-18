package com.nutrition.healthsync.daily

import com.nutrition.healthsync.network.HealthSyncApi
import com.nutrition.healthsync.storage.Pairing
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyRepositoryApiTest {
    @Test fun `diary posts only with renewable browser credentials to the signed in origin`() = runBlocking {
        val pairing = Pairing("https://example.com", "nhs_access", refreshToken = "r".repeat(43))
        val payload = """{"action":"snapshot","date":"2026-10-09"}"""
        var calls = 0
        val api = HealthSyncApi(OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            val request = chain.request()
            assertEquals("https://example.com/api/health-sync/diary/", request.url.toString())
            assertEquals("POST", request.method)
            assertEquals("Bearer nhs_access", request.header("Authorization"))
            assertEquals(payload, Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body("result".toResponseBody()).build()
        }.build())
        assertEquals("result", api.diary(pairing, payload))
        assertTrue(runCatching { api.diary(pairing.copy(refreshToken = null), payload) }.isFailure)
        assertTrue(runCatching { api.diary(pairing.copy(signInRequired = true), payload) }.isFailure)
        assertEquals(1, calls)
    }
}
