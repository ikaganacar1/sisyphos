package net.sisyphos.app.net.tls

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import javax.net.ssl.SSLException

class PinnedTlsTest {
    private val server = MockWebServer()

    @After
    fun stop() = server.shutdown()

    private fun url() = "https://127.0.0.1:${server.port}/".toHttpUrl()

    private class Rig(val ca: HeldCertificate, val serverCert: HeldCertificate)

    private fun rig(): Rig {
        val ca = HeldCertificate.Builder().certificateAuthority(0).build()
        val serverCert = HeldCertificate.Builder().signedBy(ca).addSubjectAlternativeName("127.0.0.1").build()
        return Rig(ca, serverCert)
    }

    private fun serve(rig: Rig, requireClientAuth: Boolean) {
        val certs = HandshakeCertificates.Builder()
            .heldCertificate(rig.serverCert, rig.ca.certificate)
            .addTrustedCertificate(rig.ca.certificate)
            .build()
        server.useHttps(certs.sslSocketFactory(), false)
        server.protocols = listOf(Protocol.HTTP_1_1)
        if (requireClientAuth) server.requestClientAuth().let { server.requireClientAuth() }
        server.enqueue(MockResponse().setBody("ok"))
        server.start()
    }

    private fun paired(rig: Rig): Pair<InMemoryKeyProvider, ChainStore> {
        val keys = InMemoryKeyProvider().apply { create() }
        val caForDevice = TestPki.Ca(rig.ca.certificate, rig.ca.keyPair.private)
        val store = ChainStore(TestPki.tempDir())
        store.save(TestPki.device(caForDevice, keys.publicKey()), rig.ca.certificate)
        return keys to store
    }

    @Test
    fun `mutual tls succeeds and the server sees the device certificate`() {
        val rig = rig()
        serve(rig, requireClientAuth = true)
        val (keys, store) = paired(rig)
        val client = PinnedTls.client(keys, store)
        client.newCall(Request.Builder().url(url()).build()).execute().use {
            assertEquals("ok", it.body!!.string())
            assertEquals("TLSv1.3", it.handshake!!.tlsVersion.javaName)
        }
        val seen = server.takeRequest().handshake!!.peerCertificates.first()
        assertEquals(store.device(), seen)
    }

    @Test
    fun `a server certificate from another ca is refused`() {
        val rig = rig()
        serve(rig, requireClientAuth = false)
        val (keys, _) = paired(rig)
        val otherStore = ChainStore(TestPki.tempDir())
        val other = HeldCertificate.Builder().certificateAuthority(0).build()
        otherStore.save(
            TestPki.device(TestPki.Ca(other.certificate, other.keyPair.private), keys.publicKey()),
            other.certificate,
        )
        val client = PinnedTls.client(keys, otherStore)
        try {
            client.newCall(Request.Builder().url(url()).build()).execute().close()
            fail("connected to an untrusted server")
        } catch (e: SSLException) {
            // expected
        }
    }

    @Test
    fun `the host name is verified`() {
        val ca = HeldCertificate.Builder().certificateAuthority(0).build()
        val wrongSan = HeldCertificate.Builder().signedBy(ca).addSubjectAlternativeName("10.9.9.9").build()
        serve(Rig(ca, wrongSan), requireClientAuth = false)
        val (keys, store) = paired(Rig(ca, wrongSan))
        try {
            PinnedTls.client(keys, store).newCall(Request.Builder().url(url()).build()).execute().close()
            fail("host name not verified")
        } catch (e: IOException) {
            assertTrue(e is SSLException)
        }
    }

    @Test
    fun `not paired is an error and timeouts follow the plan`() {
        try {
            PinnedTls.client(InMemoryKeyProvider(), ChainStore(TestPki.tempDir()))
            fail()
        } catch (_: IllegalStateException) {
        }
        val rig = rig()
        val (keys, store) = paired(rig)
        val client = PinnedTls.client(keys, store)
        assertEquals(3000, client.connectTimeoutMillis)
        assertEquals(30000, client.readTimeoutMillis)
        assertEquals(25000, client.pingIntervalMillis)
    }
}
