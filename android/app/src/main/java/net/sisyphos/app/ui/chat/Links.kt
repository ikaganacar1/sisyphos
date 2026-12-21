package net.sisyphos.app.ui.chat

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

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
