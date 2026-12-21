package net.sisyphos.app.pairing

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.sisyphos.app.net.tls.Csr
import net.sisyphos.app.net.tls.KeyProvider
import net.sisyphos.app.net.tls.PinnedTls
import net.sisyphos.app.net.tls.Pem
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.X509TrustManager

class EnrollException(val reason: Reason, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Reason { NETWORK, TLS, CA_MISMATCH, REFUSED, EXPIRED, TOO_LARGE, INVALID_RESPONSE, INVALID_CHAIN }
}

/** What [PairingViewModel] needs from enrollment; [EnrollClient] is the real one, tests use a fake. */
interface Enroller {
    fun enroll(payload: QrPayload, keys: KeyProvider): List<X509Certificate>
    fun cancel()
}

/**
 * Enrollment as the phone does it (A7), mirroring `enroll.fetch_ca`, `enroll.enroll` and `enroll._check_chain`.
 * Calls block: run them off the main thread. [cancel] aborts the call in flight.
 */
class EnrollClient : Enroller {
    @Volatile
    private var current: Call? = null

    override fun cancel() {
        current?.cancel()
    }

    /** Returns `[device certificate, pinned CA]`, checked against the QR payload and the device key. */
    override fun enroll(payload: QrPayload, keys: KeyProvider): List<X509Certificate> {
        val (host, port) = QrPayload.hostPort(payload.enroll)
            ?: throw EnrollException(EnrollException.Reason.INVALID_RESPONSE, "Eşleştirme adresi geçersiz.")
        val base = HttpUrl.Builder().scheme("https").host(host).port(port).build()

        val ca = fetchCa(base, payload.caSha256)
        val csr = Csr.build(payload.name, keys)
        val body = buildJsonObject {
            put("token", payload.token)
            put("csr", csr)
        }.toString()
        val raw = post(base, ca, body)
        val chain = parseChain(raw)
        try {
            checkChain(chain, ca, keys.publicKey(), payload.caSha256)
        } catch (e: CertificateException) {
            throw EnrollException(EnrollException.Reason.INVALID_CHAIN, e.message ?: CHAIN_ERROR, e)
        }
        return chain
    }

    /** `GET /ca` over the one channel that trusts anything. The CA is accepted only if it matches the QR pin. */
    private fun fetchCa(base: HttpUrl, caSha256: String): X509Certificate {
        val request = Request.Builder().url(base.newBuilder().addPathSegment("ca").build()).get().build()
        val bytes = execute(unverifiedClient(), request) { status, data ->
            if (status != 200) {
                throw EnrollException(
                    EnrollException.Reason.INVALID_RESPONSE, "Sunucu CA sertifikasını vermedi ($status).",
                )
            }
            data
        }
        val ca = try {
            Pem.certificates(String(bytes)).singleOrNull()
        } catch (e: CertificateException) {
            null
        } ?: throw EnrollException(EnrollException.Reason.INVALID_RESPONSE, "Sunucunun CA sertifikası okunamadı.")
        if (!sameHash(Pem.sha256Hex(ca), caSha256)) {
            throw EnrollException(
                EnrollException.Reason.CA_MISMATCH,
                "Sunucunun CA sertifikası eşleştirme koduyla uyuşmuyor. Kodu yeniden oluşturun.",
            )
        }
        return ca
    }

    /** `POST /enroll` over TLS 1.3 that trusts only [ca]; the host name is verified against the server's IP SAN. */
    private fun post(base: HttpUrl, ca: X509Certificate, body: String): ByteArray {
        val trust = PinnedTls.trustManagerFor(ca)
        val context = SSLContext.getInstance("TLSv1.3").apply { init(null, arrayOf(trust), SecureRandom()) }
        val client = PinnedTls.builder(context, trust)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS) // the owner answers in the terminal meanwhile
            .retryOnConnectionFailure(false) // the token is spent by the first request
            .followRedirects(false)
            .build()
        val request = Request.Builder()
            .url(base.newBuilder().addPathSegment("enroll").build())
            .post(body.toRequestBody(JSON))
            .build()
        return execute(client, request) { status, data -> if (status == 200) data else throw refusal(status, data) }
    }

    private fun refusal(status: Int, data: ByteArray): EnrollException {
        val code = try {
            ((Json.parseToJsonElement(String(data)) as? JsonObject)?.get("error") as? JsonPrimitive)?.content
        } catch (e: Exception) {
            null
        }
        return when {
            status == 410 -> EnrollException(
                EnrollException.Reason.EXPIRED, "Eşleştirme süresi doldu. Sunucuda yeni bir kod oluşturun.",
            )
            status == 403 && code == "bad_token" -> EnrollException(
                EnrollException.Reason.REFUSED, "Eşleştirme kodu geçersiz veya kullanılmış.",
            )
            status == 403 -> EnrollException(
                EnrollException.Reason.REFUSED, "Sunucu sahibi eşleştirmeyi onaylamadı.",
            )
            status == 413 -> EnrollException(EnrollException.Reason.REFUSED, "Sunucu isteği çok büyük buldu.")
            else -> EnrollException(EnrollException.Reason.REFUSED, "Eşleştirme reddedildi ($status).")
        }
    }

    private fun parseChain(raw: ByteArray): List<X509Certificate> {
        val invalid = EnrollException(
            EnrollException.Reason.INVALID_RESPONSE, "Sunucunun yanıtı bir sertifika zinciri değil.",
        )
        val pem = try {
            ((Json.parseToJsonElement(String(raw)) as? JsonObject)?.get("chain") as? JsonPrimitive)
                ?.takeIf { it.isString }?.content
        } catch (e: Exception) {
            null
        } ?: throw invalid
        return try {
            Pem.certificates(pem)
        } catch (e: CertificateException) {
            throw invalid
        }
    }

    private fun <T> execute(client: OkHttpClient, request: Request, handle: (Int, ByteArray) -> T): T {
        val call = client.newCall(request)
        current = call
        try {
            call.execute().use { response -> return handle(response.code, readLimited(response)) }
        } catch (e: EnrollException) {
            throw e
        } catch (e: SSLException) {
            throw EnrollException(
                EnrollException.Reason.TLS, "Sunucunun sertifikası doğrulanamadı veya güvenli bağlantı kurulamadı.", e,
            )
        } catch (e: IOException) {
            throw EnrollException(
                EnrollException.Reason.NETWORK, "Sunucuya ulaşılamadı. Ev Wi-Fi'sinde olduğunuzdan emin olun.", e,
            )
        } finally {
            current = null
        }
    }

    private fun readLimited(response: Response): ByteArray {
        val body = response.body ?: return ByteArray(0)
        val tooLarge = EnrollException(EnrollException.Reason.TOO_LARGE, "Sunucunun yanıtı çok büyük.")
        if (body.contentLength() > MAX_RESPONSE_BYTES) throw tooLarge
        val source = body.source()
        source.request(MAX_RESPONSE_BYTES + 1)
        if (source.buffer.size > MAX_RESPONSE_BYTES) throw tooLarge
        return source.buffer.readByteArray()
    }

    /** The single trust-all client of the app: used only for `GET /ca`, never for the POST, never exposed. */
    private fun unverifiedClient(): OkHttpClient {
        val trustAll = TrustAll()
        val context = SSLContext.getInstance("TLSv1.3").apply { init(null, arrayOf(trustAll), SecureRandom()) }
        return PinnedTls.builder(context, trustAll)
            .hostnameVerifier { _, _ -> true } // scoped to this one request; the CA is pinned by hash right after
            .readTimeout(GET_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    /** Accepts any certificate. Private to this class and used only by [unverifiedClient]. */
    @Suppress("CustomX509TrustManager", "TrustAllX509TrustManager")
    private class TrustAll : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        private const val MAX_RESPONSE_BYTES = 64L * 1024
        private const val READ_TIMEOUT_SECONDS = 130L
        private const val GET_TIMEOUT_SECONDS = 10L
        private const val CLIENT_AUTH_OID = "1.3.6.1.5.5.7.3.2"
        private const val CHAIN_ERROR = "Sunucunun verdiği sertifika zinciri geçersiz."
        private val JSON = "application/json".toMediaType()

        private fun sameHash(actual: String, expected: String): Boolean =
            MessageDigest.isEqual(actual.lowercase().toByteArray(), expected.lowercase().toByteArray())

        /**
         * `_check_chain`: exactly a device certificate plus the pinned CA, issued by it, for this key, for client use.
         * Throws [CertificateException] with a Turkish message.
         */
        fun checkChain(chain: List<X509Certificate>, ca: X509Certificate, key: PublicKey, caSha256: String) {
            if (chain.size != 2) throw CertificateException("Sunucudan gelen zincir tam olarak 2 sertifika içermeli.")
            if (!sameHash(Pem.sha256Hex(chain.last()), caSha256)) {
                throw CertificateException("Zincir eşleştirme koduyla sabitlenen CA ile bitmiyor.")
            }
            val device = chain.first()
            try {
                if (device.issuerX500Principal != ca.subjectX500Principal) throw CertificateException("issuer")
                device.verify(ca.publicKey)
            } catch (e: Exception) {
                throw CertificateException("Cihaz sertifikası sabitlenen CA tarafından verilmemiş.", e)
            }
            if (!device.publicKey.encoded.contentEquals(key.encoded)) {
                throw CertificateException("Cihaz sertifikası başka bir anahtar için verilmiş.")
            }
            val usage = try {
                device.extendedKeyUsage
            } catch (e: CertificateException) {
                null
            }
            if (usage == null || CLIENT_AUTH_OID !in usage) {
                throw CertificateException("Cihaz sertifikası istemci kimlik doğrulaması için geçerli değil.")
            }
            checkValidity(device, "Cihaz sertifikası")
            checkValidity(ca, "CA sertifikası")
        }

        /** An expired or not-yet-valid certificate must not be stored: every later handshake would fail with it. */
        private fun checkValidity(cert: X509Certificate, what: String) {
            try {
                cert.checkValidity()
            } catch (e: CertificateExpiredException) {
                throw CertificateException("$what süresi dolmuş.", e)
            } catch (e: CertificateNotYetValidException) {
                throw CertificateException("$what henüz geçerli değil; cihazın saatini kontrol edin.", e)
            }
        }
    }
}
