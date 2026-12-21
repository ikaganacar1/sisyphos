package net.sisyphos.app

import net.sisyphos.app.data.Ulid
import java.util.Locale

/** What another app asked us to put into a new conversation (the `ACTION_SEND` share target, spec §8). */
sealed interface ShareRequest {
    /** Plain text without a file: it goes into the draft. */
    data class Text(val text: String) : ShareRequest

    /** One file behind a `content://` URI; it is read right away, the grant ends with the activity. */
    data class File(val uri: String, val mime: String) : ShareRequest
}

/**
 * Parses the extras of intents that any app may send to the exported [MainActivity]. Everything here is untrusted
 * input; the functions take plain values so they run in JVM tests.
 */
object IntentInput {
    const val ACTION_SEND = "android.intent.action.SEND"
    const val MAX_SHARED_TEXT = 32_000 // the message limit of the API (spec §5.2.2)

    /** The conversation id of a notification extra: a valid ULID, else null. */
    fun conversationId(extra: String?): String? = extra?.takeIf { Ulid.isValid(it) }

    fun isAllowedShareType(mime: String?): Boolean {
        val type = mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return false
        return type.startsWith("image/") && type.length > 6 ||
            type == "application/pdf" ||
            type.startsWith("text/") && type.length > 5
    }

    /**
     * An `ACTION_SEND` intent as a request, or null when it must be ignored. A file must come as a `content://` URI
     * of an allowed type (a stream with any other scheme, such as `file://` or `http://`, cancels the whole share). Text
     * without a stream needs a text type (or none) and is cut to the message limit.
     */
    fun parseShare(action: String?, mime: String?, streamUri: String?, text: String?): ShareRequest? {
        if (action != ACTION_SEND) return null
        if (streamUri != null) {
            val uri = streamUri.trim()
            if (!uri.startsWith("content://", ignoreCase = true) || uri.length <= "content://".length) return null
            if (!isAllowedShareType(mime)) return null
            return ShareRequest.File(uri, mime!!.substringBefore(';').trim().lowercase(Locale.ROOT))
        }
        val type = mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (type != null && !type.startsWith("text/")) return null
        val body = text?.takeIf { it.isNotBlank() } ?: return null
        return ShareRequest.Text(body.take(MAX_SHARED_TEXT))
    }
}
