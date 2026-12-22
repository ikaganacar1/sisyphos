package net.sisyphos.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.NotificationManager.IMPORTANCE_DEFAULT
import android.app.NotificationManager.IMPORTANCE_HIGH
import android.app.NotificationManager.IMPORTANCE_LOW
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import net.sisyphos.app.MainActivity
import net.sisyphos.app.R
import net.sisyphos.app.data.ActiveAlert
import net.sisyphos.app.data.EventNotifier
import net.sisyphos.app.net.api.AlertLevel
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.net.events.RunErrorData
import net.sisyphos.app.tools.ToolNotifier

object Channels {
    const val CONNECTION = "connection"
    const val ALERTS = "alerts"
    const val ANSWERS = "answers"
    const val TOOLS = "tools"

    /** Creates the four channels (A13); safe to call on every start. */
    fun create(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        fun channel(id: String, name: Int, description: Int, importance: Int) {
            val channel = NotificationChannel(id, context.getString(name), importance)
            channel.description = context.getString(description)
            manager.createNotificationChannel(channel)
        }
        channel(CONNECTION, R.string.channel_connection, R.string.channel_connection_desc, IMPORTANCE_LOW)
        channel(ALERTS, R.string.channel_alerts, R.string.channel_alerts_desc, IMPORTANCE_HIGH)
        channel(ANSWERS, R.string.channel_answers, R.string.channel_answers_desc, IMPORTANCE_DEFAULT)
        channel(TOOLS, R.string.channel_tools, R.string.channel_tools_desc, IMPORTANCE_HIGH)
    }
}

/** What the notifier asks the platform to show; an interface so the decisions are testable on the JVM. */
interface NotificationPoster {
    /** [errorMessage] is null when the answer is ready, otherwise the failure text. */
    fun answer(conversationId: String?, assistantMessageId: String, errorMessage: String?)
    fun alert(alert: ActiveAlert)
    fun cancelAlert(alertId: String)

    /** Cancels every alert notification whose alert is not in [openIds] (a fresh snapshot, or none after an unpair). */
    fun cancelAlertsExcept(openIds: Set<String>)

    /** "Sisyphos telefonunda bir işlem yapmak istiyor": a proposal waits for the owner's answer. */
    fun toolRequest(proposalId: String, conversationId: String, timeoutMs: Long)
    fun cancelTool(proposalId: String)
    fun cancelAllTools()
}

/** The [ToolNotifier] of the app: the coordinator's show/cancel become the poster's tool notification. */
class AppToolNotifier(private val poster: NotificationPoster) : ToolNotifier {
    override fun show(proposalId: String, conversationId: String, timeoutMs: Long) =
        poster.toolRequest(proposalId, conversationId, timeoutMs)

    override fun cancel(proposalId: String) = poster.cancelTool(proposalId)
    override fun cancelAll() = poster.cancelAllTools()
}

/**
 * The [EventNotifier] of the app (spec §10.1): "Yanıt hazır" only while the app is not on screen and the
 * setting is on, alerts whenever their setting is on. A cancelled run is the owner's own action and is silent.
 */
class AppNotifier(
    private val poster: NotificationPoster,
    private val isForeground: () -> Boolean,
    private val answersEnabled: () -> Boolean,
    private val alertsEnabled: () -> Boolean,
) : EventNotifier {
    override fun onAlert(alert: ActiveAlert) {
        if (alertsEnabled()) poster.alert(alert)
    }

    override fun onAlertResolved(alertId: String) = poster.cancelAlert(alertId)

    override fun onAlertsSnapshot(openIds: Set<String>) = poster.cancelAlertsExcept(openIds)

    override fun onRunFinished(conversationId: String?, assistantMessageId: String, error: RunErrorData?) {
        if (error?.code == "cancelled") return
        if (isForeground() || !answersEnabled()) return
        poster.answer(conversationId, assistantMessageId, error?.let { it.message.ifBlank { it.code } })
    }
}

/** The platform side: builds and posts the notifications. */
class AndroidNotificationPoster(private val context: Context) : NotificationPoster {
    private val manager = context.getSystemService(NotificationManager::class.java)

    override fun answer(conversationId: String?, assistantMessageId: String, errorMessage: String?) {
        val title = context.getString(
            if (errorMessage == null) R.string.notify_answer_ready else R.string.notify_answer_failed,
        )
        val text = errorMessage ?: context.getString(R.string.notify_answer_open)
        val notification = NotificationCompat.Builder(context, Channels.ANSWERS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openApp(context, conversationId))
            .build()
        post(assistantMessageId.hashCode(), notification)
    }

    override fun alert(alert: ActiveAlert) {
        val critical = alert.level == AlertLevel.CRITICAL
        val prefix = context.getString(if (critical) R.string.notify_alert_critical else R.string.notify_alert_warning)
        val notification = NotificationCompat.Builder(context, Channels.ALERTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("$prefix · ${alert.title}")
            .setContentText(alert.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(alert.body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(context, null))
            .build()
        post(alertNotificationId(alert.id), notification)
    }

    override fun cancelAlert(alertId: String) = manager.cancel(alertNotificationId(alertId))

    override fun cancelAlertsExcept(openIds: Set<String>) {
        val keep = openIds.map(::alertNotificationId).toSet()
        for (active in manager.activeNotifications) {
            if (active.notification.channelId == Channels.ALERTS && active.id !in keep) manager.cancel(active.id)
        }
    }

    override fun toolRequest(proposalId: String, conversationId: String, timeoutMs: Long) {
        val public = NotificationCompat.Builder(context, Channels.TOOLS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notification_tool_public))
            .build()
        val notification = NotificationCompat.Builder(context, Channels.TOOLS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notification_tool_title))
            .setContentText(context.getString(R.string.notification_tool_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setAutoCancel(true)
            .setTimeoutAfter(timeoutMs.coerceAtLeast(1)) // the window is the card's lifetime
            .setOnlyAlertOnce(true) // onBackground() posts the same card again: no new sound each time
            .setContentIntent(openApp(context, conversationId))
            .build()
        post(toolNotificationId(proposalId), notification)
    }

    override fun cancelTool(proposalId: String) = manager.cancel(toolNotificationId(proposalId))

    override fun cancelAllTools() {
        for (active in manager.activeNotifications) {
            if (active.notification.channelId == Channels.TOOLS) manager.cancel(active.id)
        }
    }

    private fun toolNotificationId(proposalId: String) = "tool:$proposalId".hashCode()

    private fun post(id: Int, notification: Notification) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) manager.notify(id, notification)
    }

    private fun alertNotificationId(alertId: String) = "alert:$alertId".hashCode()

    companion object {
        /** Opens the app; with a conversation id the activity shows that conversation. */
        fun openApp(context: Context, conversationId: String?): PendingIntent {
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .apply { if (conversationId != null) putExtra(MainActivity.EXTRA_CONVERSATION_ID, conversationId) }
            val code = conversationId?.hashCode() ?: 0
            return PendingIntent.getActivity(
                context, code, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        const val SERVICE_NOTIFICATION_ID = 1

        /** The ongoing notice of the connection service. */
        fun connectionNotification(context: Context, state: ConnectionState): Notification {
            val text = when (state) {
                ConnectionState.Connecting -> context.getString(R.string.notify_state_connecting)
                is ConnectionState.Connected -> context.getString(
                    if (state.endpoint == EndpointKind.LAN) {
                        R.string.notify_state_lan
                    } else {
                        R.string.notify_state_public
                    },
                )
                is ConnectionState.Offline -> context.getString(R.string.notify_state_offline)
                ConnectionState.NeedsPairing -> context.getString(R.string.notify_state_repair)
            }
            return NotificationCompat.Builder(context, Channels.CONNECTION)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(openApp(context, null))
                .build()
        }
    }
}
