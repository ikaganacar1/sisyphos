package net.sisyphos.app.ui.server

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import net.sisyphos.app.AppContainer
import net.sisyphos.app.R
import net.sisyphos.app.data.ActiveAlert
import net.sisyphos.app.debug.DebugSeed
import net.sisyphos.app.net.api.AlertLevel
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.api.GpuDto
import net.sisyphos.app.net.api.MonitorSnapshot
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.components.settings.InfoCard
import net.sisyphos.app.ui.components.settings.SectionLabel
import net.sisyphos.app.ui.components.settings.StatusChip
import net.sisyphos.app.net.tls.CertificateExpiry
import net.sisyphos.app.ui.components.settings.CertificateWarning
import net.sisyphos.app.ui.conversations.TimeLabels
import net.sisyphos.app.ui.theme.Amber
import net.sisyphos.app.ui.theme.ErrorRed
import net.sisyphos.app.ui.theme.MetricStyle
import java.util.Locale
import kotlin.math.roundToInt

private class ServerVmFactory(private val container: AppContainer) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = ServerViewModel(
        fetch = { DebugSeed.monitor() ?: container.monitor.refresh() },
        alerts = container.alertsState.alerts,
        connection = container.connectionState,
    ) as T
}

/** The "Sunucu" tab (mockup 5). Polls `GET /monitor/snapshot` every 5 s while the screen is visible. */
@Composable
fun ServerTab(container: AppContainer) {
    val vm: ServerViewModel = viewModel(factory = remember(container) { ServerVmFactory(container) })
    val ui by vm.state.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(vm, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { vm.poll() }
    }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    val expiry by container.certificateExpiry.collectAsState()
    ServerContent(ui, now, expiry)
}

@Composable
internal fun ServerContent(ui: ServerUiState, nowMs: Long, expiry: CertificateExpiry) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.server_title),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.headlineMedium,
                )
                val age = sampleAgeSeconds(ui.snapshot?.sampledAt, nowMs)
                Text(
                    if (age != null) stringResource(R.string.server_sampled_ago, age)
                    else stringResource(R.string.server_sampled_unknown),
                    style = MetricStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (expiry.expiresSoon) item { CertificateWarning(expiry) }
        item { ConnectionCard(ui.connection, nowMs) }
        if (ui.unreachable) {
            item { Text(stringResource(R.string.server_unreachable), color = ErrorRed) }
        }
        item { SectionLabel(stringResource(R.string.server_alerts)) }
        if (ui.alerts.isEmpty()) {
            item {
                Text(
                    stringResource(R.string.server_alerts_none),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        } else {
            items(ui.alerts, key = { it.id }) { AlertCard(it) }
        }
        ui.snapshot?.let { snapshot -> snapshotItems(snapshot) }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.snapshotItems(snapshot: MonitorSnapshot) {
    items(snapshot.gpus, key = { "gpu${it.index}" }) { GpuCard(it) }
    item {
        InfoCard {
            Text(
                stringResource(R.string.server_running, snapshot.running.size),
                style = MaterialTheme.typography.titleMedium,
            )
            if (snapshot.running.isEmpty()) {
                Text(
                    stringResource(R.string.server_running_none),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            snapshot.running.forEach {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(it.model, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Text(runningStateLabel(it.state), style = MaterialTheme.typography.labelMedium, color = Amber)
                }
            }
        }
    }
    item {
        InfoCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.server_gateway),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(stringResource(R.string.server_inflight, snapshot.gatewayInflight), style = MetricStyle)
            }
            if (!snapshot.routerOnline) {
                Text(
                    stringResource(R.string.server_router_offline),
                    color = ErrorRed,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            snapshot.diskFreeBytes?.let { bytes ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.server_disk),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(stringResource(R.string.server_disk_free, gib(bytes)), style = MetricStyle)
                }
            }
        }
    }
}

internal fun gib(bytes: Long): String = String.format(Locale("tr"), "%,.0f", bytes / (1024.0 * 1024.0 * 1024.0))

private fun mib(value: Double): String = String.format(Locale("tr"), "%,.0f", value)

@Composable
private fun ConnectionCard(connection: ConnectionState, nowMs: Long) {
    InfoCard {
        Text(stringResource(R.string.server_conn_title), style = MaterialTheme.typography.titleMedium)
        val (status, color) = when (connection) {
            is ConnectionState.Connected ->
                stringResource(R.string.server_conn_connected) to MaterialTheme.colorScheme.primary
            ConnectionState.Connecting ->
                stringResource(R.string.models_conn_connecting) to MaterialTheme.colorScheme.onSurfaceVariant
            is ConnectionState.Offline ->
                stringResource(R.string.models_conn_offline) to MaterialTheme.colorScheme.onSurfaceVariant
            ConnectionState.NeedsPairing -> stringResource(R.string.models_conn_pairing) to ErrorRed
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusChip(status, color, filled = true)
            if (connection is ConnectionState.Connected) {
                StatusChip(
                    stringResource(
                        if (connection.endpoint == EndpointKind.LAN) {
                            R.string.server_conn_lan
                        } else {
                            R.string.server_conn_public
                        },
                    ),
                    MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (connection is ConnectionState.Offline) {
            val age = lastSeenAgeSeconds(connection.lastSeen, nowMs)
            Text(
                stringResource(R.string.server_conn_last_seen) + ": " +
                    if (age == null) stringResource(R.string.server_conn_never)
                    else stringResource(R.string.server_conn_seconds_ago, age),
                style = MetricStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun AlertCard(alert: ActiveAlert) {
    val critical = alert.level == AlertLevel.CRITICAL
    val color = if (critical) ErrorRed else Amber
    InfoCard(borderColor = color.copy(alpha = 0.5f)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusChip(
                stringResource(if (critical) R.string.server_alert_critical else R.string.server_alert_warning),
                color,
                filled = true,
            )
            alert.openedAt?.let { TimeLabels.clock(it) }?.let { opened ->
                Text(
                    stringResource(R.string.server_alert_since, opened),
                    style = MetricStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(alert.title, style = MaterialTheme.typography.titleMedium)
        if (alert.body.isNotBlank()) {
            Text(
                alert.body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun GpuCard(gpu: GpuDto) {
    val total = gpu.memTotalMib
    val used = gpu.memUsedMib
    val fraction = if (used != null && total != null && total > 0) (used / total).coerceIn(0.0, 1.0) else null
    val hot = (gpu.tempC ?: 0.0) >= 80
    InfoCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                gpu.name?.let { stringResource(R.string.server_gpu_title, gpu.index, it) }
                    ?: stringResource(R.string.server_gpu_title_noname, gpu.index),
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
            )
            gpu.tempC?.let {
                Text(
                    stringResource(R.string.server_temp, it.roundToInt()),
                    style = MetricStyle,
                    color = if (hot) ErrorRed else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        if (fraction != null && used != null && total != null) {
            LinearProgressIndicator(progress = { fraction.toFloat() }, Modifier.fillMaxWidth(), color = Amber)
            Row(Modifier.fillMaxWidth()) {
                Text(
                    stringResource(R.string.server_vram, (fraction * 100).roundToInt()),
                    Modifier.weight(1f),
                    style = MetricStyle,
                )
                Text(
                    stringResource(R.string.server_vram_values, mib(used), mib(total)),
                    style = MetricStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Row(Modifier.fillMaxWidth()) {
            gpu.utilPct?.let {
                Text(stringResource(R.string.server_util, it.roundToInt()), Modifier.weight(1f), style = MetricStyle)
            }
            gpu.powerW?.let { Text(stringResource(R.string.server_power, it.roundToInt()), style = MetricStyle) }
        }
    }
}


/** The monitor passes the router's state word through; show it in Turkish (an unknown word is shown as is). */
@Composable
private fun runningStateLabel(raw: String): String = when (raw) {
    "ready", "running" -> stringResource(R.string.server_state_ready)
    "loading", "starting" -> stringResource(R.string.server_state_loading)
    "unloading", "stopping" -> stringResource(R.string.server_state_unloading)
    "queued" -> stringResource(R.string.server_state_queued)
    "failed" -> stringResource(R.string.server_state_failed)
    else -> raw
}
