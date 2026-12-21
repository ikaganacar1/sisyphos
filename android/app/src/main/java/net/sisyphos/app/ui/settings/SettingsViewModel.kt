package net.sisyphos.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.events.ConnectionState

/** What the pairing left on the phone; read from the stored device certificate and CA. */
data class DeviceInfo(
    /** First hex characters of the CA's SHA-256 (the pinned CA). */
    val caHashPrefix: String,
    val pairedAtMillis: Long,
    val validUntilMillis: Long,
)

data class EndpointRow(val kind: EndpointKind, val address: String?, val active: Boolean)

data class SettingsUiState(
    val deviceName: String? = null,
    val device: DeviceInfo? = null,
    val endpoints: List<EndpointRow> = emptyList(),
    val keepConnected: Boolean = false,
    val alertNotifications: Boolean = true,
    val answerNotifications: Boolean = true,
    val confirmUnpair: Boolean = false,
)

class SettingsViewModel(
    deviceName: Flow<String?>,
    publicEndpoint: Flow<String?>,
    lanEndpoint: Flow<String?>,
    lastEndpoint: Flow<String?>,
    connection: Flow<ConnectionState>,
    keepConnected: Flow<Boolean>,
    alertNotifications: Flow<Boolean>,
    answerNotifications: Flow<Boolean>,
    private val setKeepConnected: suspend (Boolean) -> Unit,
    private val setAlertNotifications: suspend (Boolean) -> Unit,
    private val setAnswerNotifications: suspend (Boolean) -> Unit,
    private val unpair: () -> Unit,
    loadDevice: suspend () -> DeviceInfo?,
) : ViewModel() {
    private val device = MutableStateFlow<DeviceInfo?>(null)
    private val confirming = MutableStateFlow(false)

    init {
        viewModelScope.launch { device.value = loadDevice() }
    }

    private data class Endpoints(val public: String?, val lan: String?, val last: String?, val conn: ConnectionState)

    private val endpoints = combine(publicEndpoint, lanEndpoint, lastEndpoint, connection, ::Endpoints)
    private val toggles = combine(keepConnected, alertNotifications, answerNotifications) { k, a, n -> Triple(k, a, n) }

    val state: StateFlow<SettingsUiState> = combine(
        deviceName, device, endpoints, toggles, confirming,
    ) { name, info, ep, (keep, alerts, answers), confirm ->
        val active = (ep.conn as? ConnectionState.Connected)?.endpoint ?: EndpointKind.parse(ep.last)
        SettingsUiState(
            deviceName = name,
            device = info,
            endpoints = listOf(
                EndpointRow(EndpointKind.PUBLIC, ep.public, active == EndpointKind.PUBLIC),
                EndpointRow(EndpointKind.LAN, ep.lan, active == EndpointKind.LAN),
            ),
            keepConnected = keep,
            alertNotifications = alerts,
            answerNotifications = answers,
            confirmUnpair = confirm,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    /** The ConnectionController reacts to the stored value and starts or stops the service. */
    fun onKeepConnected(value: Boolean) {
        viewModelScope.launch { setKeepConnected(value) }
    }

    fun onAlertNotifications(value: Boolean) {
        viewModelScope.launch { setAlertNotifications(value) }
    }

    fun onAnswerNotifications(value: Boolean) {
        viewModelScope.launch { setAnswerNotifications(value) }
    }

    fun requestUnpair() = confirming.update { true }

    fun dismissUnpair() = confirming.update { false }

    fun confirmUnpair() {
        confirming.value = false
        unpair()
    }
}
