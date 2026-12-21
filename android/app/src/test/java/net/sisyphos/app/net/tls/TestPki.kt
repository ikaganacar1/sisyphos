package net.sisyphos.app.net.tls

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date

/** An in-memory EC P-256 key standing in for AndroidKeyStore. */
class InMemoryKeyProvider(private var pair: KeyPair? = null) : KeyProvider {
    override fun publicKey(): PublicKey = pair!!.public
    override fun privateKey(): PrivateKey = pair!!.private
    override fun exists() = pair != null
    override fun create() {
        pair = TestPki.newKeyPair()
    }
    override fun delete() {
        pair = null
    }
}

/** Test certificates built with BouncyCastle (no provider registration, as in the app). */
object TestPki {
    class Ca(val cert: X509Certificate, val key: PrivateKey)

    fun tempDir(): java.io.File = kotlin.io.path.createTempDirectory("pki").toFile()

    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    fun ca(name: String = "Sisyphos Device CA", notBefore: Long = -60_000, notAfter: Long = 86_400_000L): Ca {
        val pair = newKeyPair()
        val now = System.currentTimeMillis()
        val builder = JcaX509v3CertificateBuilder(
            X500Name("CN=$name"), BigInteger.valueOf(now), Date(now + notBefore), Date(now + notAfter),
            X500Name("CN=$name"), pair.public,
        )
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        return Ca(sign(builder, pair.private), pair.private)
    }

    /** A device certificate issued by [ca] for [publicKey]; [eku] null leaves the extension out. */
    fun device(
        ca: Ca,
        publicKey: PublicKey,
        name: String = "pixel",
        eku: KeyPurposeId? = KeyPurposeId.id_kp_clientAuth,
        notBefore: Long = -60_000,
        notAfter: Long = 86_400_000L,
    ): X509Certificate {
        val now = System.currentTimeMillis()
        val builder = JcaX509v3CertificateBuilder(
            ca.cert, BigInteger.valueOf(now + 1), Date(now + notBefore), Date(now + notAfter),
            X500Name("CN=$name"), publicKey,
        )
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
        if (eku != null) builder.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(eku))
        return sign(builder, ca.key)
    }

    private fun sign(builder: JcaX509v3CertificateBuilder, key: PrivateKey): X509Certificate =
        JcaX509CertificateConverter().getCertificate(
            builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(key)),
        )
}
