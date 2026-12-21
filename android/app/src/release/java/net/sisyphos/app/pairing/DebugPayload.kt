package net.sisyphos.app.pairing

import android.content.Intent

/** Release counterpart of the debug-only payload hook (A15): never reads anything from the intent. */
object DebugPayload {
    @Suppress("UNUSED_PARAMETER")
    fun fromIntent(intent: Intent?): String? = null
}
