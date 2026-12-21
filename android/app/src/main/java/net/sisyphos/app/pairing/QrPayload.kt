package net.sisyphos.app.pairing

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl

class QrPayloadException(message: String) : Exception(message)

/** The pairing QR content (spec §4.2, `pair.py`): `{"v":1,"name","public","lan","enroll","token","ca_sha256"}`. */
data class QrPayload(
    val name: String,
    val publicEndpoint: String,
    val lanEndpoint: String,
    val enroll: String,
    val token: String,
    val caSha256: String,
) {
    companion object {
        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
        private val HOST_PORT = Regex("^(\\[[0-9a-fA-F:.]+]|[A-Za-z0-9._-]+):(\\d{1,5})$")

        /** Splits a validated `host:port`; the host of an IPv6 literal comes without brackets. */
        fun hostPort(value: String): Pair<String, Int>? {
            val match = HOST_PORT.matchEntire(value) ?: return null
            val port = match.groupValues[2].toInt()
            if (port !in 1..65535) return null
            val host = match.groupValues[1].removeSurrounding("[", "]")
            // The regex alone lets through hosts such as "a..b" that HttpUrl refuses; reject them here, once.
            val ok = try {
                HttpUrl.Builder().scheme("https").host(host).port(port).build()
                true
            } catch (_: IllegalArgumentException) {
                false
            }
            return if (ok) host to port else null
        }

        fun parse(text: String): QrPayload {
            val root = try {
                Json.parseToJsonElement(text)
            } catch (e: Exception) {
                throw QrPayloadException("Bu bir Sisyphos eşleştirme kodu değil.")
            } as? JsonObject ?: throw QrPayloadException("Bu bir Sisyphos eşleştirme kodu değil.")

            val version = (root["v"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            if (version != 1) throw QrPayloadException("Eşleştirme kodunun sürümü desteklenmiyor.")

            val hash = string(root, "ca_sha256")
            if (!HEX64.matches(hash)) throw QrPayloadException("Eşleştirme kodundaki CA özeti geçersiz.")
            return QrPayload(
                name = string(root, "name"),
                publicEndpoint = endpoint(root, "public"),
                lanEndpoint = endpoint(root, "lan"),
                enroll = endpoint(root, "enroll"),
                token = string(root, "token"),
                caSha256 = hash.lowercase(),
            )
        }

        private fun string(root: JsonObject, key: String): String {
            val value: JsonElement? = root[key]
            val primitive = value as? JsonPrimitive
            if (primitive == null || !primitive.isString || primitive.content.isEmpty()) {
                throw QrPayloadException("Eşleştirme kodunda '$key' alanı eksik veya geçersiz.")
            }
            return primitive.content
        }

        private fun endpoint(root: JsonObject, key: String): String {
            val value = string(root, key)
            if (hostPort(value) == null) {
                throw QrPayloadException("Eşleştirme kodunda '$key' adresi geçersiz.")
            }
            return value
        }
    }
}
