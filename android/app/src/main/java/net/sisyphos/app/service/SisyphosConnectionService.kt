package net.sisyphos.app.service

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
import net.sisyphos.app.SisyphosApp

/**
 * The foreground service that keeps the events connection alive (A13). The [net.sisyphos.app.net.events.EventsClient]
 * itself lives in the app container, so the UI sees the same connection whether or not the service runs.
 */
class SisyphosConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val container = (application as SisyphosApp).container
        val events = container.events
        // startForegroundService() demands this within seconds, so it comes first.
        ServiceCompat.startForeground(
            this,
            AndroidNotificationPoster.SERVICE_NOTIFICATION_ID,
            AndroidNotificationPoster.connectionNotification(this, events.state.value),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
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
