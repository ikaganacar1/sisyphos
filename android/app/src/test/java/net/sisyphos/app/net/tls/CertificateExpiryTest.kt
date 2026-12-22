package net.sisyphos.app.net.tls

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class CertificateExpiryTest {
    private val day = TimeUnit.DAYS.toMillis(1)
    private val now = 1_000_000_000_000L
    private val server = MockWebServer()

    @After
    fun stop() = server.shutdown()

    @Test
    fun theEarlierOfTheTwoDecides() {
        val expiry = CertificateExpiry(deviceNotAfter = now + 400 * day, serverNotAfter = now + 20 * day, now = now)
        assertEquals(now + 20 * day, expiry.earliest)
        assertTrue(expiry.expiresSoon)
    }

    @Test
    fun thirtyDaysOutIsSoonButThirtyOneIsNot() {
        assertTrue(CertificateExpiry(now + 30 * day, null, now).expiresSoon)
        assertFalse(CertificateExpiry(now + 31 * day, now + 500 * day, now).expiresSoon)
    }

    @Test
    fun anExpiredCertificateIsSoonToo() {
        assertTrue(CertificateExpiry(now - day, now + 500 * day, now).expiresSoon)
    }

    @Test
    fun nothingKnownMeansNoWarning() {
        val expiry = CertificateExpiry(null, null, now)
        assertNull(expiry.earliest)
        assertFalse(expiry.expiresSoon)
        assertEquals(now + 5 * day, CertificateExpiry(null, now + 5 * day, now).earliest) // a server leaf alone counts
    }

    @Test
    fun theRecorderReportsTheServerLeafOfTheHandshake() {
        val ca = HeldCertificate.Builder().certificateAuthority(0).build()
        val leaf = HeldCertificate.Builder().signedBy(ca).addSubjectAlternativeName("127.0.0.1")
            .duration(90, TimeUnit.DAYS).build()
        val serverCerts = HandshakeCertificates.Builder().heldCertificate(leaf, ca.certificate).build()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.enqueue(MockResponse().setBody("ok"))
        server.start()
        val clientCerts = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build()
        val seen = mutableListOf<Long>()
        val client = OkHttpClient.Builder()
            .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
            .addNetworkInterceptor(ServerLeafRecorder { seen += it })
            .build()
        client.newCall(Request.Builder().url("https://127.0.0.1:${server.port}/".toHttpUrl()).build()).execute().close()
        assertEquals(listOf(leaf.certificate.notAfter.time), seen)
    }
}
