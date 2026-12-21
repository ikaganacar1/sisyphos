package net.sisyphos.app.net.tls

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

/** PEM reading and writing for certificates and CSRs. */
object Pem {
    private val LINE_BREAK = "\n".toByteArray()

    fun encode(label: String, der: ByteArray): String {
        val body = Base64.getMimeEncoder(64, LINE_BREAK).encodeToString(der)
        return "-----BEGIN $label-----\n$body\n-----END $label-----\n"
    }

    fun encode(cert: X509Certificate): String = encode("CERTIFICATE", cert.encoded)

    /** All certificates in [text], in order. Throws [CertificateException] when none can be read. */
    fun certificates(text: String): List<X509Certificate> {
        val parsed = try {
            CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(text.toByteArray()))
        } catch (e: CertificateException) {
            throw e
        } catch (e: RuntimeException) {
            throw CertificateException("Unreadable PEM", e)
        }
        val certs = parsed.filterIsInstance<X509Certificate>()
        if (certs.isEmpty()) throw CertificateException("No certificate in PEM")
        return certs
    }

    /** Lowercase hex SHA-256 of the certificate DER: the server's `sha256_hex`. */
    fun sha256Hex(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
}
