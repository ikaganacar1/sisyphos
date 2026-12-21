package net.sisyphos.app.pairing

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonPrimitive
import net.sisyphos.app.net.tls.InMemoryKeyProvider
import net.sisyphos.app.net.tls.Pem
import net.sisyphos.app.net.tls.TestPki
import okhttp3.Protocol
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.pkcs.PKCS10CertificationRequest
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.StringReader

class EnrollClientTest {
    private val server = MockWebServer()
    private val ca = HeldCertificate.Builder().certificateAuthority(0).build()
    private val pki = TestPki.Ca(ca.certificate, ca.keyPair.private)
    private val keys = InMemoryKeyProvider().apply { create() }
    private var enrollStatus = 200
    private var enrollBody: ((String) -> String)? = null
    private var postCount = 0
    private var postedBody = ""
    private val paths = mutableListOf<String>()

    @After
    fun stop() = server.shutdown()

    private fun start(sanIp: String = "127.0.0.1", caPem: String = Pem.encode(ca.certificate)) {
        val serverCert = HeldCertificate.Builder().signedBy(ca).addSubjectAlternativeName(sanIp).build()
        val certs = HandshakeCertificates.Builder().heldCertificate(serverCert, ca.certificate).build()
        server.useHttps(certs.sslSocketFactory(), false)
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                paths += "${request.method} ${request.path}"
                return when ("${request.method} ${request.path}") {
                    "GET /ca" -> MockResponse().setBody(caPem)
                    "POST /enroll" -> {
                        postCount++
                        val text = request.body.readUtf8()
                        postedBody = text
                        MockResponse().setResponseCode(enrollStatus).setBody(enrollBody?.invoke(text) ?: issue(text))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    /** What the real server does: take the CSR, issue a client certificate for its key, return the chain. */
    private fun issue(requestJson: String): String {
        val csrPem = Json.parseToJsonElement(requestJson).jsonObject["csr"]!!.jsonPrimitive.content
        val csr = PEMParser(StringReader(csrPem)).readObject() as PKCS10CertificationRequest
        val publicKey = JcaPEMKeyConverter().getPublicKey(csr.subjectPublicKeyInfo)
        val device = TestPki.device(pki, publicKey)
        val chain = Pem.encode(device) + Pem.encode(ca.certificate)
        return buildJsonObject { put("chain", chain) }.toString()
    }

    private fun payload(hash: String = Pem.sha256Hex(ca.certificate)) = QrPayload(
        name = "pixel", publicEndpoint = "203.0.113.7:25565", lanEndpoint = "192.168.1.5:25565",
        enroll = "127.0.0.1:${server.port}", token = "tok", caSha256 = hash,
    )

    private fun failure(block: () -> Unit): EnrollException {
        try {
            block()
        } catch (e: EnrollException) {
            return e
        }
        fail("expected EnrollException")
        throw AssertionError()
    }

    @Test
    fun `success returns the checked chain`() {
        start()
        val chain = EnrollClient().enroll(payload(), keys)
        assertEquals(2, chain.size)
        assertEquals(ca.certificate, chain.last())
        assertEquals("pixel", chain.first().subjectX500Principal.name.removePrefix("CN="))
        assertEquals(listOf("GET /ca", "POST /enroll"), paths)
        val posted = Json.parseToJsonElement(postedBody)
        assertEquals("tok", posted.jsonObject["token"]!!.jsonPrimitive.content)
        assertTrue(posted.jsonObject["csr"]!!.jsonPrimitive.content.startsWith("-----BEGIN CERTIFICATE REQUEST-----"))
    }

    @Test
    fun `ca mismatch fails before any post`() {
        start()
        val e = failure { EnrollClient().enroll(payload(hash = "00".repeat(32)), keys) }
        assertEquals(EnrollException.Reason.CA_MISMATCH, e.reason)
        assertEquals(listOf("GET /ca"), paths)
        assertEquals(0, postCount)
    }

    @Test
    fun `a different ca served than pinned fails before any post`() {
        val other = HeldCertificate.Builder().certificateAuthority(0).build()
        start(caPem = Pem.encode(other.certificate))
        val e = failure { EnrollClient().enroll(payload(), keys) }
        assertEquals(EnrollException.Reason.CA_MISMATCH, e.reason)
        assertEquals(0, postCount)
    }

    @Test
    fun `403 is a refusal`() {
        enrollStatus = 403
        enrollBody = { """{"error":"bad_token"}""" }
        start()
        val e = failure { EnrollClient().enroll(payload(), keys) }
        assertEquals(EnrollException.Reason.REFUSED, e.reason)
    }

    @Test
    fun `410 means the window is over`() {
        enrollStatus = 410
        enrollBody = { """{"error":"closed"}""" }
        start()
        assertEquals(EnrollException.Reason.EXPIRED, failure { EnrollClient().enroll(payload(), keys) }.reason)
    }

    @Test
    fun `an oversize response is an error`() {
        enrollBody = { "x".repeat(70 * 1024) }
        start()
        assertEquals(EnrollException.Reason.TOO_LARGE, failure { EnrollClient().enroll(payload(), keys) }.reason)
    }

    @Test
    fun `a chain with a wrong key is rejected after the post`() {
        enrollBody = { _ ->
            val other = TestPki.newKeyPair().public
            val chain = Pem.encode(TestPki.device(pki, other)) + Pem.encode(ca.certificate)
            buildJsonObject { put("chain", chain) }.toString()
        }
        start()
        assertEquals(EnrollException.Reason.INVALID_CHAIN, failure { EnrollClient().enroll(payload(), keys) }.reason)
    }

    @Test
    fun `a malformed response body is an error`() {
        enrollBody = { "not json" }
        start()
        assertEquals(EnrollException.Reason.INVALID_RESPONSE, failure { EnrollClient().enroll(payload(), keys) }.reason)
    }

    @Test
    fun `the host name is still verified for the post`() {
        start(sanIp = "10.9.9.9") // GET /ca (trust-all) works, the verified POST must not
        val e = failure { EnrollClient().enroll(payload(), keys) }
        assertEquals(EnrollException.Reason.TLS, e.reason)
        assertEquals(0, postCount)
    }

    @Test
    fun `an unreachable server is a network error`() {
        start()
        val port = server.port
        server.shutdown()
        val unreachable = payload().copy(enroll = "127.0.0.1:$port")
        assertEquals(EnrollException.Reason.NETWORK, failure { EnrollClient().enroll(unreachable, keys) }.reason)
    }
}
