package net.sisyphos.app.debug

import android.content.Intent
import net.sisyphos.app.AppContainer

/** Release counterpart of the debug-only sample data hook: never reads the intent, never seeds. */
object DebugSeed {
    @Suppress("UNUSED_PARAMETER")
    fun requested(intent: Intent?): Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun openId(intent: Intent?): String? = null

    @Suppress("UNUSED_PARAMETER")
    suspend fun seed(container: AppContainer) = Unit
}
