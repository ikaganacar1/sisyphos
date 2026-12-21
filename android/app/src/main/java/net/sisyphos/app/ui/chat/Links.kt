package net.sisyphos.app.ui.chat

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.platform.UriHandler

/** Opens a source page in the browser (ACTION_VIEW). Returns false when the URL is unsafe or nothing handles it. */
fun openWebUrl(context: Context, url: String): Boolean {
    if (!Citations.isWebUrl(url)) return false
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url.trim())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}

/**
 * The only way a link of an answer is opened: Compose's link handling (`LinkAnnotation.Url` of the Markdown
 * renderer) goes through `LocalUriHandler`, and this handler lets http(s) pages through and drops everything else
 * (`tel:`, `sms:`, `intent:`, `market:`, custom schemes), because the text comes from a model or a web page.
 */
class WebOnlyUriHandler(private val open: (String) -> Boolean) : UriHandler {
    override fun openUri(uri: String) {
        if (Citations.isWebUrl(uri)) open(uri)
    }
}
