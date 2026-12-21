package net.sisyphos.app.net.api

import java.io.IOException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import net.sisyphos.app.pairing.QrPayload
import okhttp3.HttpUrl

enum class EndpointKind(val wire: String) {
    PUBLIC("public"),
    LAN("lan");

    companion object {
        fun parse(value: String?): EndpointKind? = entries.firstOrNull { it.wire == value }
    }
}

data class Endpoint(val kind: EndpointKind, val url: HttpUrl)

/**
 * Chooses between the public and the LAN endpoint (A8): the one that worked last goes first (the connect
 * timeout of 3 s lives in the OkHttp client), then the other. The connection owner reports the winner with
 * [markSuccess]; REST calls then use [current]. [scheme] is `https` everywhere except in tests.
 */
class EndpointSelector(
    private val scheme: String = "https",
    private val onWinner: (EndpointKind) -> Unit = {},
) {
    @Volatile
    private var state: State? = null

    private class State(val public: String, val lan: String, val last: EndpointKind?)

    /** Sets the `host:port` pairs from the pairing QR and the remembered winner. */
    fun configure(publicEndpoint: String, lanEndpoint: String, last: EndpointKind?) {
        state = State(publicEndpoint, lanEndpoint, last)
    }

    fun clear() {
        state = null
    }

    val isConfigured: Boolean get() = state != null

    /** Endpoints in the order to try; one entry when both addresses are the same. */
    fun candidates(): List<Endpoint> {
        val s = state ?: return emptyList()
        val order = if (s.last == EndpointKind.LAN) {
            listOf(EndpointKind.LAN to s.lan, EndpointKind.PUBLIC to s.public)
        } else {
            listOf(EndpointKind.PUBLIC to s.public, EndpointKind.LAN to s.lan)
        }
        return order.distinctBy { it.second }.mapNotNull { (kind, value) -> url(value)?.let { Endpoint(kind, it) } }
    }

    /** The base URL for REST: the first candidate. Throws when the app is not paired. */
    fun current(): HttpUrl = candidates().firstOrNull()?.url ?: error("No endpoints configured")

    fun markSuccess(kind: EndpointKind) {
        val s = state ?: return
        if (s.last == kind) return
        state = State(s.public, s.lan, kind)
        onWinner(kind)
    }

    private fun url(value: String): HttpUrl? {
        val (host, port) = QrPayload.hostPort(value) ?: return null
        return HttpUrl.Builder().scheme(scheme).host(host).port(port).build()
    }

    companion object {
        /**
         * Whether a failed attempt justifies trying the other endpoint: the address was unreachable. A TLS or
         * certificate problem is surfaced instead, because the other address would not fix it and TLS is
         * never loosened.
         */
        fun shouldTryNext(error: Throwable): Boolean {
            var cause: Throwable? = error
            while (cause != null) {
                if (cause is SSLException || cause is CertificateException) return false
                cause = cause.cause?.takeIf { it !== cause }
            }
            return error is IOException
        }
    }
}
