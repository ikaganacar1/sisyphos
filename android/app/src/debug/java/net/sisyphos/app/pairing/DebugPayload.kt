package net.sisyphos.app.pairing

import android.content.Intent

/**
 * Debug builds only (A15): `adb shell am start -n net.sisyphos.app/.MainActivity --es qr '<json>'` hands the
 * pairing payload over without a camera. The release source set has a no-op object of the same name.
 */
object DebugPayload {
    fun fromIntent(intent: Intent?): String? = intent?.getStringExtra("qr")
}
