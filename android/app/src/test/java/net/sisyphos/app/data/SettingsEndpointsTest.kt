package net.sisyphos.app.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsEndpointsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun endpointsRoundTripAndClearPairingKeepsToggles() = runTest {
        val store = PreferenceDataStoreFactory.create(scope = backgroundScope) { tmp.newFile("e.preferences_pb") }
        val settings = Settings(store)
        assertNull(settings.publicEndpoint.first())
        assertFalse(settings.notificationPermissionAsked.first())
        settings.setEndpoints("example.net:25565", "192.168.1.5:25565")
        settings.setLastEndpoint("lan")
        settings.setKeepConnected(true)
        settings.setNotificationPermissionAsked(true)
        assertEquals("example.net:25565", settings.publicEndpoint.first())
        assertEquals("192.168.1.5:25565", settings.lanEndpoint.first())
        settings.clearPairing()
        assertNull(settings.publicEndpoint.first())
        assertNull(settings.lanEndpoint.first())
        assertNull(settings.lastEndpoint.first())
        assertTrue(settings.keepConnected.first())
        assertTrue(settings.notificationPermissionAsked.first())
    }

    @Test
    fun theServerCertificateExpiryIsKeptUntilThePairingIsCleared() = runTest {
        val store = PreferenceDataStoreFactory.create(scope = backgroundScope) { tmp.newFile("c.preferences_pb") }
        val settings = Settings(store)
        assertNull(settings.serverCertNotAfter.first())
        settings.setServerCertNotAfter(1_800_000_000_000L)
        assertEquals(1_800_000_000_000L, settings.serverCertNotAfter.first())
        settings.clearPairing()
        assertNull(settings.serverCertNotAfter.first())
    }
}
