package net.sisyphos.app.service

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import net.sisyphos.app.data.ActiveAlert
import net.sisyphos.app.net.api.AlertLevel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlertNotificationsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun alert(id: String) = ActiveAlert(id, AlertLevel.WARNING, "t-$id", "b-$id")

    private fun shownTitles(): Set<String> = app.getSystemService(NotificationManager::class.java).activeNotifications
        .filter { it.notification.channelId == Channels.ALERTS }
        .map { it.notification.extras.getString("android.title")!!.substringAfter(": ") }.toSet()

    @Test
    fun aFreshSnapshotCancelsTheNotificationsOfAlertsThatAreGone() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Channels.create(app)
        val poster = AndroidNotificationPoster(app)
        poster.alert(alert("a1"))
        poster.alert(alert("a2"))
        assertEquals(setOf("t-a1", "t-a2"), shownTitles())

        poster.cancelAlertsExcept(setOf("a2")) // a1 resolved while the phone was not listening
        assertEquals(setOf("t-a2"), shownTitles())

        poster.cancelAlertsExcept(emptySet()) // unpaired
        assertEquals(emptySet<String>(), shownTitles())
    }
}
