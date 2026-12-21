package net.sisyphos.app.net.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A non-2xx answer. `code` comes from the error envelope, or is `http_error` when there is none (spec §5). */
class ApiException(val status: Int, val code: String, override val message: String) :
    Exception("$status $code: $message") {

    val isUnauthorized: Boolean get() = status == 401 || code == "unauthorized"
    val isDeviceRevoked: Boolean get() = code == "device_revoked"

    companion object {
        const val HTTP_ERROR = "http_error"

        /** Builds the exception from a response body that may be empty, truncated or not JSON at all. */
        fun fromBody(status: Int, body: String?): ApiException {
            val envelope = try {
                if (body.isNullOrBlank()) null else ApiJson.decodeFromString(ErrorEnvelope.serializer(), body)
            } catch (_: Exception) {
                null
            }
            val error = envelope?.error
            val code = error?.code?.takeIf { it.isNotBlank() } ?: HTTP_ERROR
            val message = error?.message?.takeIf { it.isNotBlank() } ?: "HTTP $status"
            return ApiException(status, code, message)
        }
    }
}

@Serializable
internal data class ErrorEnvelope(@SerialName("error") val error: ErrorBody? = null)

@Serializable
internal data class ErrorBody(val code: String? = null, val message: String? = null)
