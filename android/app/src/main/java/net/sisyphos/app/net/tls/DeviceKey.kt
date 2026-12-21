package net.sisyphos.app.net.tls

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec

/** Alias of the device key inside AndroidKeyStore, and the alias the TLS key manager offers (A5, A6). */
const val DEVICE_KEY_ALIAS = "sisyphos-device"

/** Where the EC P-256 device key lives. Tests use an in-memory implementation. */
interface KeyProvider {
    fun publicKey(): PublicKey
    fun privateKey(): PrivateKey
    fun exists(): Boolean
    fun create()
    fun delete()
}

/**
 * The real provider: a non-exportable EC P-256 key in AndroidKeyStore (A5). StrongBox is tried first and
 * dropped when the device has none or refuses the key spec. BouncyCastle is never registered as a JCA provider anywhere.
 */
class AndroidKeyStoreProvider(private val alias: String = DEVICE_KEY_ALIAS) : KeyProvider {

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    override fun exists(): Boolean = keyStore().containsAlias(alias)

    override fun publicKey(): PublicKey =
        keyStore().getCertificate(alias)?.publicKey ?: error("No device key '$alias'")

    override fun privateKey(): PrivateKey =
        keyStore().getKey(alias, null) as? PrivateKey ?: error("No device key '$alias'")

    override fun create() {
        // StrongBox may be missing (StrongBoxUnavailableException) or may refuse the key spec, e.g. the extra
        // DIGEST_NONE (ProviderException, InvalidAlgorithmParameterException). Any failure falls back to the
        // regular hardware-backed keystore after dropping a partial alias.
        try {
            generate(strongBox = true)
        } catch (_: Exception) {
            runCatching { delete() }
            generate(strongBox = false)
        }
    }

    override fun delete() {
        val store = keyStore()
        if (store.containsAlias(alias)) store.deleteEntry(alias)
    }

    private fun generate(strongBox: Boolean) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // DIGEST_NONE is required next to SHA-256: for TLS client authentication Conscrypt signs the
            // handshake hash of an AndroidKeyStore EC key through NONEwithECDSA over a pre-hashed digest,
            // and the handshake fails if the key does not allow it. CSR signing still uses SHA256withECDSA.
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE)
            .setIsStrongBoxBacked(strongBox)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).apply {
            initialize(spec)
            generateKeyPair()
        }
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
    }
}
