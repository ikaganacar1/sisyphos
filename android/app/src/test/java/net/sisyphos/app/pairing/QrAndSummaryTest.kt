package net.sisyphos.app.pairing

import net.sisyphos.app.net.tls.TestPki
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

class QrAndSummaryTest {
    private val hash = "ab".repeat(32)
    private fun json(v: String = "1", hash: String = this.hash, enroll: String = "192.168.1.5:25567") =
        """{"v":$v,"name":"pixel","public":"203.0.113.7:25565","lan":"192.168.1.5:25565",""" +
            """"enroll":"$enroll","token":"tok","ca_sha256":"$hash"}"""

    private fun assertRejected(text: String) {
        try {
            QrPayload.parse(text)
            fail("accepted: $text")
        } catch (_: QrPayloadException) {
        }
    }

    @Test
    fun `good payload parses`() {
        val p = QrPayload.parse(json())
        assertEquals("pixel", p.name)
        assertEquals("203.0.113.7:25565", p.publicEndpoint)
        assertEquals("192.168.1.5:25565", p.lanEndpoint)
        assertEquals("192.168.1.5:25567", p.enroll)
        assertEquals("tok", p.token)
        assertEquals(hash, p.caSha256)
    }

    @Test
    fun `missing field is rejected`() {
        assertRejected(json().replace(""""token":"tok",""", ""))
        assertRejected(json().replace(""""name":"pixel",""", ""))
    }

    @Test
    fun `wrong types are rejected`() {
        assertRejected(json().replace(""""token":"tok"""", """"token":5"""))
        assertRejected(json(v = "\"1\""))
    }

    @Test
    fun `bad hash is rejected`() {
        assertRejected(json(hash = "ab".repeat(31)))
        assertRejected(json(hash = "zz".repeat(32)))
    }

    @Test
    fun `bad version is rejected`() {
        assertRejected(json(v = "2"))
        assertRejected(json(v = "null"))
    }

    @Test
    fun `bad host port forms are rejected`() {
        assertRejected(json(enroll = "192.168.1.5"))
        assertRejected(json(enroll = "192.168.1.5:99999"))
        assertRejected(json(enroll = "https://host:25567"))
        assertRejected(json(enroll = "host/path:25567"))
        assertRejected("not json")
        assertRejected("[]")
    }

    @Test
    fun `hosts that HttpUrl refuses are rejected`() {
        for (bad in listOf("a..b:25567", ".a:1", "[1:2:3]:1", "[::::]:1")) {
            assertNull(bad, QrPayload.hostPort(bad))
        }
        assertRejected(json(enroll = "a..b:25567"))
        assertRejected(json().replace("203.0.113.7:25565", "x..y:1"))
        assertRejected(json().replace("192.168.1.5:25565", "x..y:1"))
    }

    @Test
    fun `host port splitting`() {
        assertEquals("192.168.1.5" to 25567, QrPayload.hostPort("192.168.1.5:25567"))
        assertEquals("fd00::1" to 1, QrPayload.hostPort("[fd00::1]:1"))
        assertNull(QrPayload.hostPort("host:0"))
    }

    @Test
    fun `key summary equals the Python value for a fixed key`() {
        // key derived in Python from a fixed scalar; expected value from pair.key_summary
        val spki = Base64.getDecoder().decode(
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAERxw+dYxJBChbun5TEY7Q9SSt6wdX0lvS+Oew1236cUzdUg96yoqLkXrMN/" +
                "Ud6PDJu+OthYOC5wLcJaEtCfeoWA==",
        )
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
        assertEquals("c4d9:1143:230d:3307", keySummary(key))
    }

    @Test
    fun `key summary is computed from the SubjectPublicKeyInfo DER`() {
        val key = TestPki.newKeyPair().public
        val der = SubjectPublicKeyInfo.getInstance(key.encoded).encoded
        val hex = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
        val expected = (0 until 16 step 4).joinToString(":") { hex.substring(it, it + 4) }
        assertEquals(expected, keySummary(key))
    }
}
