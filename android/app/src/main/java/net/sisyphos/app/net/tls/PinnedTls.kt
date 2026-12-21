package net.sisyphos.app.net.tls

import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.TlsVersion
import java.net.Socket
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/** The mTLS client of A6: TLS 1.3 only, the Sisyphos CA as the only trust anchor, the device key for client auth. */
object PinnedTls {
    private val TLS13_ONLY: ConnectionSpec = ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS)
        .tlsVersions(TlsVersion.TLS_1_3)
        .build()

    /** Throws [IllegalStateException] when the app is not paired yet. */
    fun client(keys: KeyProvider, chains: ChainStore): OkHttpClient {
        val chain = chains.chain() ?: error("Not paired: no device certificate")
        val trust = trustManagerFor(chain.last())
        val context = SSLContext.getInstance("TLSv1.3")
        context.init(arrayOf<KeyManager>(DeviceKeyManager(keys, chain)), arrayOf(trust), SecureRandom())
        return builder(context, trust)
            .readTimeout(30, TimeUnit.SECONDS)
            .pingInterval(25, TimeUnit.SECONDS)
            .build()
    }

    /** A client builder that trusts only [ca] and speaks TLS 1.3 only; hostname verification stays at the default. */
    internal fun builder(context: SSLContext, trust: X509TrustManager): OkHttpClient.Builder =
        OkHttpClient.Builder()
            .sslSocketFactory(context.socketFactory, trust)
            .connectionSpecs(listOf(TLS13_ONLY))
            .connectTimeout(3, TimeUnit.SECONDS)

    internal fun connectionSpecs(): List<ConnectionSpec> = listOf(TLS13_ONLY)

    /** A trust manager whose only anchor is [ca]; system CAs are never consulted. */
    internal fun trustManagerFor(ca: X509Certificate): X509TrustManager {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("sisyphos-ca", ca)
        }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(store)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().single()
    }

    /** Always offers the device key and the stored chain, whatever the server asks for. */
    private class DeviceKeyManager(
        private val keys: KeyProvider,
        private val chain: List<X509Certificate>,
    ) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(DEVICE_KEY_ALIAS)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
            DEVICE_KEY_ALIAS

        override fun chooseEngineClientAlias(
            keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?,
        ) = DEVICE_KEY_ALIAS

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == DEVICE_KEY_ALIAS) chain.toTypedArray() else null

        override fun getPrivateKey(alias: String?): PrivateKey? =
            if (alias == DEVICE_KEY_ALIAS) keys.privateKey() else null

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
            null
    }
}
