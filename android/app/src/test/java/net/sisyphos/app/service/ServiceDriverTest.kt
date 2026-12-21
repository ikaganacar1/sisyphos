package net.sisyphos.app.service

import org.junit.Assert.assertEquals
import org.junit.Test

class ServiceDriverTest {
    private var starts = 0
    private var stops = 0
    private var refuse = false
    private val driver = ServiceDriver(
        start = {
            starts++
            if (refuse) throw IllegalStateException("background start")
        },
        stop = { stops++ },
    )

    @Test
    fun aRefusedBackgroundStartIsRetriedOnTheNextForeground() {
        refuse = true
        driver.apply(run = true, foreground = false) // keepConnected on, app in the background: refused
        assertEquals(1, starts)
        refuse = false
        // the wish (run) stays true, only the foreground changes
        driver.apply(run = true, foreground = true)
        assertEquals(2, starts)
        assertEquals(0, stops)
    }

    @Test
    fun aRunningServiceIsNotStartedAgainExceptOnAForegroundTransition() {
        driver.apply(run = true, foreground = false)
        driver.apply(run = true, foreground = false)
        assertEquals(1, starts)
        driver.apply(run = true, foreground = true) // harmless restart command
        assertEquals(2, starts)
        driver.apply(run = true, foreground = true)
        assertEquals(2, starts)
    }

    @Test
    fun stopsOnlyAServiceThatWasStarted() {
        driver.apply(run = false, foreground = false)
        assertEquals(0, stops)
        driver.apply(run = true, foreground = true)
        driver.apply(run = false, foreground = false)
        assertEquals(1, stops)
    }

    @Test
    fun aServiceWhoseStartIsPendingIsNeverStoppedByTheController() {
        ServiceStatus.running = false
        ServiceStatus.wishStarted() // startForegroundService issued, onStartCommand not yet run
        assertEquals(false, ServiceStatus.wishEnded()) // no stopService: the service sees wanted == false itself
        assertEquals(false, ServiceStatus.wanted)
    }

    @Test
    fun aRunningServiceIsStoppedWhenTheWishEnds() {
        ServiceStatus.wishStarted()
        ServiceStatus.running = true
        assertEquals(true, ServiceStatus.wishEnded())
        ServiceStatus.running = false
    }
}
