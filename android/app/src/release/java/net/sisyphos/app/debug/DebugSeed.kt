package net.sisyphos.app.debug

import android.content.Intent
import kotlinx.coroutines.flow.StateFlow
import net.sisyphos.app.AppContainer
import net.sisyphos.app.net.api.HealthDto
import net.sisyphos.app.net.api.MonitorSnapshot
import net.sisyphos.app.net.api.RepairResponse
import net.sisyphos.app.net.events.ConnectionState

/** Release counterpart of the debug-only sample data hook: never reads the intent, never seeds. */
object DebugSeed {
    /** Sample data instead of a server: never in a release. */
    const val active: Boolean = false

    val connection: StateFlow<ConnectionState>? = null

    fun monitor(): MonitorSnapshot? = null

    fun health(): HealthDto? = null

    @Suppress("UNUSED_PARAMETER")
    fun repair(finding: String): RepairResponse? = null

    val hour: Int? = null

    @Suppress("UNUSED_PARAMETER")
    fun requested(intent: Intent?): Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun openId(intent: Intent?): String? = null

    @Suppress("UNUSED_PARAMETER")
    suspend fun seed(container: AppContainer) = Unit
}
