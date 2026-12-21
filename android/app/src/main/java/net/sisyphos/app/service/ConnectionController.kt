package net.sisyphos.app.service

import android.content.Context
import net.sisyphos.app.AppLog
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
 * Shared between the controller and the service, so that nobody stops a service whose start is still pending
 * (`stopService` before `startForeground` ran ends in `ForegroundServiceDidNotStartInTimeException`). The controller
 * records its [wanted] state and only calls `stopService` once the service reports that it [running] (it did
 * `startForeground`); a service that starts while the wish is already off stops itself. Both fields are volatile and
 * each side writes its own before reading the other's, so at least one of them notices the other.
 */
object ServiceStatus {
    @Volatile var running = false
    /** null until the controller has decided (a sticky restart after process death keeps running meanwhile). */
    @Volatile var wanted: Boolean? = null

    /** The wish ended: true when the service is already in the foreground and has to be stopped now. */
    fun wishEnded(): Boolean {
        wanted = false
        return running
    }

    fun wishStarted() {
        wanted = true
    }
}

/**
 * Starts and stops [SisyphosConnectionService] from [shouldRunService] (A13). It lives with the process, so a
 * backgrounded app with "Sürekli bağlı" off drops the connection and one with it on keeps it.
 */
class ConnectionController(private val context: Context, private val container: AppContainer) {
    fun install(scope: CoroutineScope) {
        val driver = ServiceDriver(
            start = {
                ServiceStatus.wishStarted()
                ContextCompat.startForegroundService(context, SisyphosConnectionService.intent(context))
            },
            stop = { if (ServiceStatus.wishEnded()) context.stopService(SisyphosConnectionService.intent(context)) },
            log = { AppLog.d("ConnectionController", it) },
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
                .collect { (run, foreground) ->
                    // A service that survived the process (sticky restart) is stopped even if this driver never
                    // started one; a start that is still pending stops itself (see ServiceStatus).
                    if (!run && ServiceStatus.wishEnded()) context.stopService(SisyphosConnectionService.intent(context))
                    driver.apply(run, foreground)
                }
        }
    }
}
