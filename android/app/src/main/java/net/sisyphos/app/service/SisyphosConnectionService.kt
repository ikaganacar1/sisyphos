package net.sisyphos.app.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import net.sisyphos.app.AppLog
import net.sisyphos.app.SisyphosApp

/**
 * The foreground service that keeps the events connection alive (A13). The [net.sisyphos.app.net.events.EventsClient]
 * itself lives in the app container, so the UI sees the same connection whether or not the service runs.
 */
open class SisyphosConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission") // without the permission the notification is not shown; nothing else depends on it
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val container = (application as SisyphosApp).container
        val events = container.events
        // startForegroundService() demands this within seconds, so it comes first.
        try {
            enterForeground(AndroidNotificationPoster.connectionNotification(this, events.state.value))
        } catch (e: IllegalStateException) {
            // A system restart of the sticky service in the background is refused (ForegroundServiceStartNotAllowed).
            // Stop cleanly; the controller starts the service again the next time the app is in the foreground.
            return refused(e)
        } catch (e: SecurityException) {
            return refused(e)
        }
        ServiceStatus.running = true
        // The controller may have withdrawn the wish while this start was pending; the service decides.
        if (!container.isPaired || ServiceStatus.wanted == false) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        events.start()
        watcher?.cancel()
        watcher = scope.launch {
            events.state.collect { state ->
                val service = this@SisyphosConnectionService
                val notification = AndroidNotificationPoster.connectionNotification(service, state)
                runCatching {
                    NotificationManagerCompat.from(service)
                        .notify(AndroidNotificationPoster.SERVICE_NOTIFICATION_ID, notification)
                }
            }
        }
        return START_STICKY
    }

    /** The `startForeground` call; a seam so that a test can refuse it. */
    protected open fun enterForeground(notification: Notification) {
        ServiceCompat.startForeground(
            this,
            AndroidNotificationPoster.SERVICE_NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
    }

    private fun refused(e: Exception): Int {
        AppLog.d("ConnectionService", "foreground start refused: ${e.message}")
        ServiceStatus.running = false
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        ServiceStatus.running = false
        scope.cancel()
        (application as SisyphosApp).container.events.stop()
        super.onDestroy()
    }

    companion object {
        fun intent(context: Context) = Intent(context, SisyphosConnectionService::class.java)
    }
}
