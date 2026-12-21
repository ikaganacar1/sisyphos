package net.sisyphos.app.net.api

import okhttp3.Interceptor
import okhttp3.Response

/**
 * Watches REST answers for "this device is no longer accepted" (401, or 403 `device_revoked`) and calls
 * [onRevoked]; the response itself passes on unchanged so the caller still sees the [ApiException].
 */
class RevocationInterceptor(private val onRevoked: () -> Unit) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        when (response.code) {
            401 -> onRevoked()
            403 -> {
                val body = runCatching { response.peekBody(PEEK_BYTES).string() }.getOrNull()
                if (ApiException.fromBody(403, body).isDeviceRevoked) onRevoked()
            }
        }
        return response
    }

    private companion object {
        const val PEEK_BYTES = 8L * 1024
    }
}
