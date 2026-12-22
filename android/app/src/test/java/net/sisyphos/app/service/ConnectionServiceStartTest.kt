package net.sisyphos.app.service

import android.app.Notification
import android.app.Service
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConnectionServiceStartTest {
    private fun refusedWith(error: Exception) {
        ServiceStatus.running = false
        val service = object : SisyphosConnectionService() {
            override fun enterForeground(notification: Notification) = throw error
        }
        ServiceController.of(service, Intent()).create()
        // a system restart of the sticky service in the background: startForeground is refused
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 1))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(ServiceStatus.running)
    }

    @Test
    fun aRefusedForegroundStartStopsTheServiceCleanlyAndIsNotSticky() =
        refusedWith(IllegalStateException("ForegroundServiceStartNotAllowedException"))

    @Test
    fun aMissingPermissionForTheForegroundTypeIsHandledTheSameWay() = refusedWith(SecurityException("type"))
}
