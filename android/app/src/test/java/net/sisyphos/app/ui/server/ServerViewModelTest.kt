package net.sisyphos.app.ui.server

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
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
import net.sisyphos.app.net.api.ApiException
import net.sisyphos.app.net.api.CardLoad
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.api.GpuDto
import net.sisyphos.app.net.api.HealthDto
import net.sisyphos.app.net.api.LoadHistory
import net.sisyphos.app.net.api.MonitorSnapshot
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.stone.RIDGE_SAMPLES
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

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

    private fun loads(vararg values: MonitorSnapshot): ServerViewModel {
        val queue = ArrayDeque(values.toList())
        return ServerViewModel(fetch = { queue.removeFirst() }, alerts = alerts, connection = connection)
    }

    @Test
    fun theGatewaysHistoryIsShownAsItCame() = runTest(dispatcher) {
        val sent = LoadHistory(10.0, listOf(CardLoad(0, List(50) { it.toDouble() }), CardLoad(1, emptyList())))
        val vm = loads(MonitorSnapshot(sampledAt = "t", gpus = listOf(GpuDto(0, utilPct = 90.0)), load = sent))
        val collector = launch { vm.state.collect { } }
        vm.pollOnce()
        val ui = vm.state.value
        assertEquals(setOf(0), ui.load.keys) // a card without samples has no mountain
        assertEquals(RIDGE_SAMPLES, ui.load.getValue(0).size)
        assertEquals(0.49f, ui.load.getValue(0).last(), 0.001f)
        assertEquals(10.0, ui.sampleSeconds, 0.0)
        collector.cancel()
    }

    @Test
    fun withoutAHistoryTheScreenRemembersWhatItSaw() = runTest(dispatcher) {
        val vm = loads(
            MonitorSnapshot(sampledAt = "t1", gpus = listOf(GpuDto(0, utilPct = 20.0))),
            MonitorSnapshot(sampledAt = "t2", gpus = listOf(GpuDto(0, utilPct = 140.0))),
        )
        val collector = launch { vm.state.collect { } }
        vm.pollOnce()
        vm.pollOnce()
        assertEquals(listOf(0.2f, 1f), vm.state.value.load[0])
        assertEquals(5.0, vm.state.value.sampleSeconds, 0.0)
        assertEquals(2, vm.state.value.samples)
        collector.cancel()
    }

    private var reports = 0
    private var health: suspend () -> HealthDto = { HealthDto(at = "2026-12-22 21:04:00") }

    private fun healthVm() = ServerViewModel(
        fetch = { MonitorSnapshot() }, alerts = alerts, connection = connection, fetchHealth = { reports++; health() },
    )

    @Test
    fun theReportIsMeasuredOnlyWhenAskedAndOnceAtATime() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        health = { gate.await(); HealthDto(at = "2026-12-22 21:04:00") }
        val vm = healthVm()
        val collector = launch { vm.state.collect { } }
        vm.pollOnce()
        assertEquals(0, reports)
        val first = launch { vm.measure() }
        launch { vm.measure() }
        assertEquals(1, reports)
        assertTrue(vm.state.value.health.measuring)
        gate.complete(Unit)
        first.join()
        assertEquals("21:04", vm.state.value.health.report?.clock())
        assertFalse(vm.state.value.health.measuring)
        collector.cancel()
    }

    @Test
    fun aFailedMeasurementKeepsTheOlderReportAndSaysWhy() = runTest(dispatcher) {
        val vm = healthVm()
        val collector = launch { vm.state.collect { } }
        vm.measure()
        health = { throw ApiException(503, "server_doctor_unavailable", "Doktor servisi çalışmıyor.") }
        vm.measure()
        assertEquals("Doktor servisi çalışmıyor.", vm.state.value.health.problem)
        assertEquals("21:04", vm.state.value.health.report?.clock())
        health = { throw IOException("down") }
        vm.measure()
        assertEquals("", vm.state.value.health.problem)
        health = { HealthDto() }
        vm.measure()
        assertNull(vm.state.value.health.problem)
        collector.cancel()
    }

    @Test
    fun anOlderGatewayHasNoHealthSection() = runTest(dispatcher) {
        val vm = healthVm()
        val collector = launch { vm.state.collect { } }
        assertTrue(vm.state.value.health.offered)
        health = { throw ApiException(404, "not_found", "Bulunamadı.") }
        vm.measure()
        assertFalse(vm.state.value.health.offered)
        collector.cancel()
    }
}
