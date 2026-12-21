package net.sisyphos.app.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import net.sisyphos.app.net.api.AlertDto
import net.sisyphos.app.net.api.ModelDto
import net.sisyphos.app.net.api.ModelState
import net.sisyphos.app.net.api.ModelsResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StateAndSettingsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun modelsReplaceAllKeepsDefaultsAndMapsUnknownStates() {
        val state = ModelsState()
        state.replaceAll(
            ModelsResponse(
                items = listOf(ModelDto("a", state = "ready"), ModelDto("b", state = "weird")),
                defaultText = "a",
                defaultVision = null,
            ),
        )
        assertEquals(listOf(ModelState.READY, ModelState.UNKNOWN), state.models.value.map { it.state })
        assertEquals("a" to null, state.defaults.value)
    }

    @Test
    fun alertsSeedRaiseReplaceAndResolve() {
        val alerts = AlertsState()
        alerts.replaceAll(listOf(AlertDto("1", "warning", "t", "b")))
        alerts.raise(
            net.sisyphos.app.net.events.AlertEventData("2", "critical", "t2", "b2"),
        )
        alerts.raise(net.sisyphos.app.net.events.AlertEventData("1", "critical", "t1b", "b"))
        assertEquals(listOf("2", "1"), alerts.alerts.value.map { it.id })
        assertEquals("t1b", alerts.alerts.value.last().title)
        alerts.resolve("2")
        assertEquals(listOf("1"), alerts.alerts.value.map { it.id })
    }

    @Test
    fun settingsDefaultsAndRoundTrip() = runTest {
        val store = PreferenceDataStoreFactory.create(scope = backgroundScope) { tmp.newFile("s.preferences_pb") }
        val settings = Settings(store)
        assertNull(settings.lastEndpoint.first())
        assertFalse(settings.keepConnected.first())
        assertTrue(settings.alertNotifications.first())
        assertTrue(settings.answerNotifications.first())
        settings.setLastEndpoint("lan")
        settings.setKeepConnected(true)
        settings.setAlertNotifications(false)
        settings.setDeviceName("Pixel")
        assertEquals("lan", settings.lastEndpoint.first())
        assertTrue(settings.keepConnected.first())
        assertFalse(settings.alertNotifications.first())
        assertEquals("Pixel", settings.deviceName.first())
        settings.setLastEndpoint(null)
        assertNull(settings.lastEndpoint.first())
    }
}
