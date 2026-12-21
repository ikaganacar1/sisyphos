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
 * Starts [start] and stops [stop] the connection service from the wish ([run], see [shouldRunService]) and
 * the foreground state, and remembers whether the service really runs. Android refuses a foreground start from
 * the background (an [IllegalStateException]); the wish alone does not change on the next foreground, so the
 * driver retries on every transition to the foreground and whenever the last start did not succeed. Starting
 * a service that already runs is harmless.
 */
class ServiceDriver(private val start: () -> Unit, private val stop: () -> Unit, private val log: (String) -> Unit = {}) {
    private var running = false
    private var wasForeground = false

    fun apply(run: Boolean, foreground: Boolean) {
        val foregroundEdge = foreground && !wasForeground
        wasForeground = foreground
        if (!run) {
            if (running) stop()
            running = false
            return
        }
        if (running && !foregroundEdge) return
        running = try {
            start()
            true
        } catch (e: IllegalStateException) {
            log("service start refused: ${e.message}")
            false
        }
    }
}

/**
 * Starts and stops [SisyphosConnectionService] from [shouldRunService] (A13). It lives with the process, so a
 * backgrounded app with "Sürekli bağlı" off drops the connection and one with it on keeps it.
 */
class ConnectionController(private val context: Context, private val container: AppContainer) {
    fun install(scope: CoroutineScope) {
        val driver = ServiceDriver(
            start = { ContextCompat.startForegroundService(context, SisyphosConnectionService.intent(context)) },
            stop = { context.stopService(SisyphosConnectionService.intent(context)) },
            log = { Log.w("ConnectionController", it) },
        )
        scope.launch {
            combine(
                combine(
                    container.paired,
                    container.events.state.map { it is ConnectionState.NeedsPairing }.distinctUntilChanged(),
                    container.settings.keepConnected,
                    container.foreground.state,
                    ::shouldRunService,
                ),
                container.foreground.state,
            ) { run, foreground -> run to foreground }
                .distinctUntilChanged()
                .collect { (run, foreground) -> driver.apply(run, foreground) }
        }
    }
}
