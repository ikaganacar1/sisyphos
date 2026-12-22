package net.sisyphos.app.service

import net.sisyphos.app.data.ActiveAlert
import net.sisyphos.app.net.api.AlertLevel
import net.sisyphos.app.net.events.RunErrorData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceAndNotifierTest {
    @Test
    fun serviceRunsWhileKeptConnectedOrInTheForeground() {
        assertTrue(shouldRunService(paired = true, needsPairing = false, keepConnected = true, foreground = false))
        assertTrue(shouldRunService(paired = true, needsPairing = false, keepConnected = false, foreground = true))
        assertFalse(shouldRunService(paired = true, needsPairing = false, keepConnected = false, foreground = false))
    }

    @Test
    fun serviceNeverRunsUnpairedOrRevoked() {
        assertFalse(shouldRunService(paired = false, needsPairing = false, keepConnected = true, foreground = true))
        assertFalse(shouldRunService(paired = true, needsPairing = true, keepConnected = true, foreground = true))
    }

    private class FakePoster : NotificationPoster {
        val answers = mutableListOf<Triple<String?, String, String?>>()
        val alerts = mutableListOf<ActiveAlert>()
        val cancelled = mutableListOf<String>()
        override fun answer(conversationId: String?, assistantMessageId: String, errorMessage: String?) {
            answers += Triple(conversationId, assistantMessageId, errorMessage)
        }

        override fun alert(alert: ActiveAlert) {
            alerts += alert
        }

        override fun cancelAlert(alertId: String) {
            cancelled += alertId
        }

        val keptAlerts = mutableListOf<Set<String>>()
        override fun cancelAlertsExcept(openIds: Set<String>) {
            keptAlerts += openIds
        }

        val toolRequests = mutableListOf<Pair<String, String>>()
        val toolTimeouts = mutableListOf<Long>()
        val toolCancelled = mutableListOf<String>()
        var allToolsCancelled = 0
        override fun toolRequest(proposalId: String, conversationId: String, timeoutMs: Long) {
            toolRequests += proposalId to conversationId
            toolTimeouts += timeoutMs
        }

        override fun cancelAllTools() {
            allToolsCancelled++
        }

        override fun cancelTool(proposalId: String) {
            toolCancelled += proposalId
        }
    }

    private fun notifier(
        poster: FakePoster,
        foreground: Boolean = false,
        answers: Boolean = true,
        alerts: Boolean = true,
    ) = AppNotifier(poster, { foreground }, { answers }, { alerts })

    private val alert = ActiveAlert("a1", AlertLevel.CRITICAL, "GPU sıcak", "92 C")

    @Test
    fun answerReadyOnlyInTheBackgroundWithTheSettingOn() {
        val background = FakePoster().also { notifier(it).onRunFinished("c1", "m1", null) }
        assertEquals(listOf(Triple<String?, String, String?>("c1", "m1", null)), background.answers)

        val foreground = FakePoster().also { notifier(it, foreground = true).onRunFinished("c1", "m1", null) }
        assertTrue(foreground.answers.isEmpty())

        val off = FakePoster().also { notifier(it, answers = false).onRunFinished("c1", "m1", null) }
        assertTrue(off.answers.isEmpty())
    }

    @Test
    fun failedRunCarriesTheMessageAndCancelledStaysSilent() {
        val poster = FakePoster()
        val n = notifier(poster)
        n.onRunFinished("c1", "m1", RunErrorData("r", "m1", "model_load_failed", "Model yüklenemedi."))
        n.onRunFinished("c1", "m2", RunErrorData("r", "m2", "cancelled", "İptal edildi."))
        assertEquals(listOf(Triple<String?, String, String?>("c1", "m1", "Model yüklenemedi.")), poster.answers)
    }

    @Test
    fun alertsFollowTheirSettingEvenInTheForegroundAndResolveCancels() {
        val poster = FakePoster()
        notifier(poster, foreground = true).onAlert(alert)
        assertEquals(listOf(alert), poster.alerts)
        notifier(poster, alerts = false).onAlert(alert.copy(id = "a2"))
        assertEquals(1, poster.alerts.size)
        notifier(poster, alerts = false).onAlertResolved("a1")
        assertEquals(listOf("a1"), poster.cancelled)
    }

    @Test
    fun theToolNotifierPostsAndCancels() {
        val poster = FakePoster()
        val notifier = AppToolNotifier(poster)
        notifier.show("p1", "c1", 25_000L)
        notifier.cancel("p1")
        notifier.cancelAll()
        assertEquals(listOf(25_000L), poster.toolTimeouts)
        assertEquals(1, poster.allToolsCancelled)
        assertEquals(listOf("p1" to "c1"), poster.toolRequests)
        assertEquals(listOf("p1"), poster.toolCancelled)
    }

    @Test
    fun aSnapshotKeepsOnlyTheNotificationsOfOpenAlerts() {
        val poster = FakePoster()
        notifier(poster).onAlertsSnapshot(setOf("a1", "a2"))
        assertEquals(listOf(setOf("a1", "a2")), poster.keptAlerts)
    }
}
