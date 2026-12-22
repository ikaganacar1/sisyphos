package net.sisyphos.app.net.tls

import okhttp3.Interceptor
import okhttp3.Response
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit

/**
 * When the certificates behind this pairing end: the device leaf (stored) and the server leaf last seen in a
 * handshake, both as epoch milliseconds. They last two years and nothing renews them, so the screens warn
 * [WARN_DAYS] days ahead. [now] is the time the values were judged at.
 */
data class CertificateExpiry(val deviceNotAfter: Long?, val serverNotAfter: Long?, val now: Long) {
    /** The earlier of the two, or null when neither is known (not paired, or no handshake seen yet). */
    val earliest: Long? get() = listOfNotNull(deviceNotAfter, serverNotAfter).minOrNull()

    /** True when [earliest] lies within [WARN_DAYS] days from [now], or has passed already. */
    val expiresSoon: Boolean get() = earliest?.let { it - now <= TimeUnit.DAYS.toMillis(WARN_DAYS) } ?: false

    companion object {
        const val WARN_DAYS = 30L
    }
}

/**
 * A network interceptor that reports the `notAfter` of the server's leaf certificate after each handshake it sees
 * (every call on a connection reports it; [onLeaf] is expected to ignore repeats).
 */
class ServerLeafRecorder(private val onLeaf: (notAfter: Long) -> Unit) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        (chain.connection()?.handshake()?.peerCertificates?.firstOrNull() as? X509Certificate)
            ?.let { onLeaf(it.notAfter.time) }
        return chain.proceed(chain.request())
    }
}
