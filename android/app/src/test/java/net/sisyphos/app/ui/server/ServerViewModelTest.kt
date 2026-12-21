package net.sisyphos.app.ui.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import net.sisyphos.app.data.ActiveAlert
import net.sisyphos.app.net.api.AlertLevel
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.api.MonitorSnapshot
import net.sisyphos.app.net.events.ConnectionState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ServerViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val alerts = MutableStateFlow<List<ActiveAlert>>(emptyList())
    private val connection = MutableStateFlow<ConnectionState>(ConnectionState.Connecting)
    private var fetches = 0
    private var failing = false
    private var sampledAt: String? = null

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm() = ServerViewModel(
        fetch = {
            fetches++
            if (failing) throw IOException("down")
            MonitorSnapshot(sampledAt = sampledAt, gatewayInflight = fetches)
        },
        alerts = alerts,
        connection = connection,
    )

    @Test
    fun pollsEveryFiveSecondsUntilCancelled() = runTest(dispatcher) {
        val vm = vm()
        val job = launch { vm.poll() }
        assertEquals(1, fetches)
        advanceTimeBy(5_001)
        assertEquals(2, fetches)
        advanceTimeBy(5_000)
        assertEquals(3, fetches)
        job.cancel()
        advanceTimeBy(20_000)
        assertEquals(3, fetches)
    }

    @Test
    fun failureKeepsLastSnapshotAndMarksItStale() = runTest(dispatcher) {
        val collector = launch { vm().also { vmRef = it }.state.collect { } }
        val vm = vmRef
        vm.pollOnce()
        assertFalse(vm.state.value.unreachable)
        failing = true
        vm.pollOnce()
        assertTrue(vm.state.value.unreachable)
        assertEquals(1, vm.state.value.snapshot?.gatewayInflight)
        failing = false
        vm.pollOnce()
        assertFalse(vm.state.value.unreachable)
        collector.cancel()
    }

    private lateinit var vmRef: ServerViewModel

    @Test
    fun nullSampledAtMeansNotKnownYet() = runTest(dispatcher) {
        val vm = vm()
        val collector = launch { vm.state.collect { } }
        assertFalse(vm.state.value.sampleUnknown)
        vm.pollOnce()
        assertTrue(vm.state.value.sampleUnknown)
        collector.cancel()
    }

    @Test
    fun alertsAndConnectionFlowThrough() = runTest(dispatcher) {
        val vm = vm()
        val collector = launch { vm.state.collect { } }
        alerts.value = listOf(ActiveAlert("a1", AlertLevel.WARNING, "GPU 0 sıcak", "86 °C"))
        connection.value = ConnectionState.Connected(EndpointKind.LAN)
        assertEquals("a1", vm.state.value.alerts.single().id)
        assertEquals(ConnectionState.Connected(EndpointKind.LAN), vm.state.value.connection)
        collector.cancel()
    }

    @Test
    fun ageHelpers() {
        val now = java.time.Instant.parse("2026-12-22T10:00:10Z").toEpochMilli()
        assertEquals(10L, sampleAgeSeconds("2026-12-22T10:00:00Z", now))
        assertEquals(0L, sampleAgeSeconds("2026-12-22T10:00:30Z", now))
        assertNull(sampleAgeSeconds(null, now))
        assertNull(sampleAgeSeconds("garbage", now))
        assertEquals(4L, lastSeenAgeSeconds(now - 4_500, now))
        assertNull(lastSeenAgeSeconds(null, now))
    }
}
