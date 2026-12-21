package net.sisyphos.app.net.api

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class RevocationInterceptorTest {
    private val server = MockWebServer().also { it.start() }
    private var calls = 0
    private val client = OkHttpClient.Builder().addInterceptor(RevocationInterceptor { calls++ }).build()

    @After
    fun tearDown() = server.shutdown()

    private fun get(code: Int, body: String): Int {
        server.enqueue(MockResponse().setResponseCode(code).setBody(body))
        client.newCall(Request.Builder().url(server.url("/api/v1/hello")).build()).execute().use { return it.code }
    }

    @Test
    fun deviceRevokedAndUnauthorizedTriggerButOthersDoNot() {
        assertEquals(200, get(200, "{}"))
        assertEquals(0, calls)
        assertEquals(403, get(403, """{"error":{"code":"forbidden","message":"x"}}"""))
        assertEquals(0, calls)
        assertEquals(502, get(502, """{"error":{"code":"upstream_error","message":"x"}}"""))
        assertEquals(0, calls)
        assertEquals(403, get(403, """{"error":{"code":"device_revoked","message":"x"}}"""))
        assertEquals(1, calls)
        assertEquals(401, get(401, ""))
        assertEquals(2, calls)
    }
}
