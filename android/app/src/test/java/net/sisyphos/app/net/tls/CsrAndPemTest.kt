package net.sisyphos.app.net.tls

import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder
import org.bouncycastle.pkcs.PKCS10CertificationRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.StringReader
import java.security.MessageDigest
import java.security.cert.CertificateException

class CsrAndPemTest {
    @Test
    fun `csr round trip carries the name and the key and verifies`() {
        val keys = InMemoryKeyProvider().apply { create() }
        val pem = Csr.build("pixel-9", keys)
        assertTrue(pem.startsWith("-----BEGIN CERTIFICATE REQUEST-----\n"))
        val request = PEMParser(StringReader(pem)).readObject() as PKCS10CertificationRequest
        assertEquals("pixel-9", request.subject.getRDNs(BCStyle.CN).single().first.value.toString())
        assertEquals("1.2.840.10045.4.3.2", request.signatureAlgorithm.algorithm.id) // ecdsa-with-SHA256
        assertArrayEquals(keys.publicKey().encoded, request.subjectPublicKeyInfo.encoded)
        assertTrue(request.isSignatureValid(JcaContentVerifierProviderBuilder().build(keys.publicKey())))
    }

    @Test
    fun `a name with special characters stays one common name`() {
        val keys = InMemoryKeyProvider().apply { create() }
        val request = PEMParser(StringReader(Csr.build("a,O=evil", keys))).readObject() as PKCS10CertificationRequest
        assertEquals(1, request.subject.rdNs.size)
        assertEquals("a,O=evil", request.subject.getRDNs(BCStyle.CN).single().first.value.toString())
    }

    @Test
    fun `pem round trip and sha256 hex`() {
        val ca = TestPki.ca()
        val text = Pem.encode(ca.cert) + Pem.encode(ca.cert)
        val parsed = Pem.certificates(text)
        assertEquals(2, parsed.size)
        assertEquals(ca.cert, parsed[0])
        val hex = Pem.sha256Hex(ca.cert)
        assertEquals(64, hex.length)
        assertEquals(hex.lowercase(), hex)
        assertEquals(
            MessageDigest.getInstance("SHA-256").digest(ca.cert.encoded).joinToString("") { "%02x".format(it) },
            hex,
        )
    }

    @Test
    fun `pem rejects garbage`() {
        try {
            Pem.certificates("not a certificate")
            fail()
        } catch (_: CertificateException) {
        }
    }

    @Test
    fun `chain store writes both files atomically and reads them back`() {
        val dir = TestPki.tempDir().resolve("pki")
        val store = ChainStore(dir)
        assertFalse(store.isPaired())
        assertEquals(null, store.chain())
        val ca = TestPki.ca()
        val device = TestPki.device(ca, TestPki.newKeyPair().public)
        store.save(device, ca.cert)
        assertTrue(store.isPaired())
        assertEquals(listOf(device, ca.cert), store.chain())
        assertEquals(setOf("ca.crt", "device.crt"), dir.list()!!.toSet()) // no temp files left
        val second = TestPki.device(ca, TestPki.newKeyPair().public, "other")
        store.save(second, ca.cert)
        assertEquals(second, store.device())
        store.clear()
        assertFalse(store.isPaired())
    }

    @Test
    fun `an expired device certificate is reported`() {
        val ca = TestPki.ca()
        val key = TestPki.newKeyPair()
        val store = ChainStore(TestPki.tempDir())
        assertFalse(store.isDeviceExpired()) // nothing stored
        store.save(TestPki.device(ca, key.public, notBefore = -120_000, notAfter = -60_000), ca.cert)
        assertTrue(store.isDeviceExpired())
        store.save(TestPki.device(ca, key.public, notAfter = 3_600_000), ca.cert)
        assertFalse(store.isDeviceExpired())
        assertTrue(store.isDeviceExpired(now = System.currentTimeMillis() + 7_200_000))
    }
}
