package net.sisyphos.app.service

import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import net.sisyphos.app.AppContainer
import net.sisyphos.app.net.events.ConnectionState

/**
 * Starts and stops [SisyphosConnectionService] from [shouldRunService] (A13). It lives with the process, so a
 * backgrounded app with "Sürekli bağlı" off drops the connection and one with it on keeps it.
 */
class ConnectionController(private val context: Context, private val container: AppContainer) {
    fun install(scope: CoroutineScope) {
        scope.launch {
            combine(
                container.paired,
                container.events.state.map { it is ConnectionState.NeedsPairing }.distinctUntilChanged(),
                container.settings.keepConnected,
                container.foreground.state,
                ::shouldRunService,
            ).distinctUntilChanged().collect { run ->
                try {
                    if (run) {
                        ContextCompat.startForegroundService(context, SisyphosConnectionService.intent(context))
                    } else {
                        context.stopService(SisyphosConnectionService.intent(context))
                    }
                } catch (e: IllegalStateException) {
                    // Android refuses a foreground start from the background; the next foreground retries.
                    Log.w("ConnectionController", "service start refused: ${e.message}")
                }
            }
        }
    }
}
