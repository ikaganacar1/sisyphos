package net.sisyphos.app.net.tls

import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder

object Csr {
    /**
     * PEM PKCS#10 request with CN = [name], signed SHA256withECDSA by the device key. The signer has no explicit
     * JCA provider, so the Signature lookup reaches the AndroidKeyStore key (A5).
     */
    fun build(name: String, keys: KeyProvider): String {
        val subject = X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, name).build()
        val signer = JcaContentSignerBuilder("SHA256withECDSA").build(keys.privateKey())
        val request = JcaPKCS10CertificationRequestBuilder(subject, keys.publicKey()).build(signer)
        return Pem.encode("CERTIFICATE REQUEST", request.encoded)
    }
}
