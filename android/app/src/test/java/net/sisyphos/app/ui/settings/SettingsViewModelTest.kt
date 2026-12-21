package net.sisyphos.app.ui.settings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.events.ConnectionState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val keep = MutableStateFlow(false)
    private val alerts = MutableStateFlow(true)
    private val answers = MutableStateFlow(true)
    private val last = MutableStateFlow<String?>("lan")
    private val connection = MutableStateFlow<ConnectionState>(ConnectionState.Connecting)
    private var unpaired = 0
    private val info = DeviceInfo("0a1b2c3d4e5f", 1_000, 2_000)

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm() = SettingsViewModel(
        deviceName = MutableStateFlow("kagan-telefon"),
        publicEndpoint = MutableStateFlow("pub:25565"),
        lanEndpoint = MutableStateFlow("lan:25565"),
        lastEndpoint = last,
        connection = connection,
        keepConnected = keep,
        alertNotifications = alerts,
        answerNotifications = answers,
        setKeepConnected = { keep.value = it },
        setAlertNotifications = { alerts.value = it },
        setAnswerNotifications = { answers.value = it },
        unpair = { unpaired++ },
        loadDevice = { info },
    )

    @Test
    fun exposesDeviceEndpointsAndToggles() = runTest(dispatcher) {
        val vm = vm()
        val job = launch { vm.state.collect { } }
        val ui = vm.state.value
        assertEquals("kagan-telefon", ui.deviceName)
        assertEquals(info, ui.device)
        assertEquals(listOf("pub:25565", "lan:25565"), ui.endpoints.map { it.address })
        // Not connected: the remembered endpoint counts as the active one.
        assertEquals(listOf(false, true), ui.endpoints.map { it.active })
        connection.value = ConnectionState.Connected(EndpointKind.PUBLIC)
        assertEquals(listOf(true, false), vm.state.value.endpoints.map { it.active })
        job.cancel()
    }

    @Test
    fun togglesWriteThroughToSettings() = runTest(dispatcher) {
        val vm = vm()
        val job = launch { vm.state.collect { } }
        vm.onKeepConnected(true)
        vm.onAlertNotifications(false)
        vm.onAnswerNotifications(false)
        val ui = vm.state.value
        assertTrue(ui.keepConnected)
        assertFalse(ui.alertNotifications)
        assertFalse(ui.answerNotifications)
        job.cancel()
    }

    @Test
    fun unpairNeedsConfirmation() = runTest(dispatcher) {
        val vm = vm()
        val job = launch { vm.state.collect { } }
        vm.requestUnpair()
        assertTrue(vm.state.value.confirmUnpair)
        assertEquals(0, unpaired)
        vm.dismissUnpair()
        assertFalse(vm.state.value.confirmUnpair)
        assertEquals(0, unpaired)
        vm.requestUnpair()
        vm.confirmUnpair()
        assertEquals(1, unpaired)
        assertFalse(vm.state.value.confirmUnpair)
        job.cancel()
    }

    @Test
    fun localNetworkPermissionOnlyOnApi37Plus() {
        assertFalse(needsLocalNetworkPermission(36))
        assertTrue(needsLocalNetworkPermission(37))
        assertEquals("0a1b2c", hexPrefix(byteArrayOf(0x0a, 0x1b, 0x2c, 0x3d), 6))
    }
}
