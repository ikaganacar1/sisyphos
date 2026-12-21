package net.sisyphos.app.pairing

import net.sisyphos.app.net.tls.Pem
import net.sisyphos.app.net.tls.TestPki
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.cert.CertificateException
import java.security.cert.X509Certificate

class ChainCheckTest {
    private val ca = TestPki.ca()
    private val key = TestPki.newKeyPair()
    private val hash = Pem.sha256Hex(ca.cert)
    private val good get() = TestPki.device(ca, key.public)

    private fun assertRejects(chain: List<X509Certificate>, pinned: X509Certificate = ca.cert, hash: String = this.hash,
                              publicKey: java.security.PublicKey = key.public) {
        try {
            EnrollClient.checkChain(chain, pinned, publicKey, hash)
            fail("chain accepted")
        } catch (_: CertificateException) {
        }
    }

    @Test
    fun `accepts a good chain`() {
        EnrollClient.checkChain(listOf(good, ca.cert), ca.cert, key.public, hash)
    }

    @Test
    fun `rejects one or three certificates`() {
        assertRejects(listOf(good))
        assertRejects(listOf(good, ca.cert, ca.cert))
        assertRejects(emptyList())
    }

    @Test
    fun `rejects a chain that does not end in the pinned ca`() {
        val other = TestPki.ca("Other CA")
        assertRejects(listOf(TestPki.device(other, key.public), other.cert))
    }

    @Test
    fun `rejects a device certificate not issued by the ca`() {
        val other = TestPki.ca("Other CA")
        assertRejects(listOf(TestPki.device(other, key.public), ca.cert))
        // same issuer name, different signing key
        val impostor = TestPki.ca()
        assertRejects(listOf(TestPki.device(impostor, key.public), ca.cert))
    }

    @Test
    fun `rejects a device certificate without clientAuth`() {
        assertRejects(listOf(TestPki.device(ca, key.public, eku = null), ca.cert))
        assertRejects(
            listOf(TestPki.device(ca, key.public, eku = KeyPurposeId.id_kp_serverAuth), ca.cert),
        )
    }

    @Test
    fun `rejects a different key`() {
        assertRejects(listOf(TestPki.device(ca, TestPki.newKeyPair().public), ca.cert))
    }

    private fun messageOf(chain: List<X509Certificate>, pinned: X509Certificate = ca.cert, hash: String = this.hash): String =
        try {
            EnrollClient.checkChain(chain, pinned, key.public, hash)
            fail("chain accepted")
            ""
        } catch (e: CertificateException) {
            e.message.orEmpty()
        }

    @Test
    fun `rejects an expired or not yet valid device certificate`() {
        val hour = 3_600_000L
        val expired = TestPki.device(ca, key.public, notBefore = -2 * hour, notAfter = -hour)
        assertTrue(messageOf(listOf(expired, ca.cert)).contains("Cihaz sertifikası süresi dolmuş"))
        val future = TestPki.device(ca, key.public, notBefore = hour, notAfter = 2 * hour)
        assertTrue(messageOf(listOf(future, ca.cert)).contains("Cihaz sertifikası henüz geçerli değil"))
    }

    @Test
    fun `rejects an expired ca`() {
        val hour = 3_600_000L
        val oldCa = TestPki.ca("Old CA", notBefore = -2 * hour, notAfter = -hour)
        val device = TestPki.device(oldCa, key.public)
        val message = messageOf(listOf(device, oldCa.cert), oldCa.cert, Pem.sha256Hex(oldCa.cert))
        assertTrue(message.contains("süresi dolmuş"))
    }
}
