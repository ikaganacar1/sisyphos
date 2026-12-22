package net.sisyphos.app.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The same bound as the gateway (plan P4a T10): valid UTF-8 and valid JSON, at most 16 KiB. */
object ResultBounds {
    const val LIMIT_BYTES = 16 * 1024

    fun bound(result: JsonElement): JsonElement {
        val text = result.toString()
        if (size(text) <= LIMIT_BYTES) return result
        var low = 0
        var high = text.length
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (size(envelope(prefix(text, middle)).toString()) <= LIMIT_BYTES) low = middle else high = middle - 1
        }
        return envelope(prefix(text, low))
    }

    /** At most [chars] UTF-16 units, never ending between the two halves of a surrogate pair. */
    private fun prefix(text: String, chars: Int): String =
        if (chars in 1 until text.length && Character.isHighSurrogate(text[chars - 1])) {
            text.substring(0, chars - 1)
        } else {
            text.substring(0, chars)
        }

    private fun envelope(partial: String) = buildJsonObject {
        put("truncated", true)
        put("partial", partial)
    }

    private fun size(text: String) = text.toByteArray(Charsets.UTF_8).size
}
