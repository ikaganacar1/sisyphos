package net.sisyphos.app.ui.models

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import net.sisyphos.app.AppContainer
import net.sisyphos.app.R
import net.sisyphos.app.data.ModelInfo
import net.sisyphos.app.debug.DebugSeed
import net.sisyphos.app.net.api.ModelState
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.ui.components.settings.InfoCard
import net.sisyphos.app.ui.components.settings.SectionLabel
import net.sisyphos.app.ui.components.settings.StatusChip
import net.sisyphos.app.ui.theme.Amber
import net.sisyphos.app.ui.theme.ErrorRed
import net.sisyphos.app.ui.theme.MetricStyle

private class ModelsVmFactory(private val container: AppContainer) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = ModelsViewModel(
        models = container.modelsState.models,
        defaults = container.modelsState.defaults,
        refresh = { if (!DebugSeed.active) container.models.refresh() },
        action = { name, verb -> container.api.modelAction(name, verb) },
        inflight = { container.monitor.refresh().gatewayInflight },
    ) as T
}

/** The "Modeller" tab (mockup 4). */
@Composable
fun ModelsTab(container: AppContainer) {
    val vm: ModelsViewModel = viewModel(factory = remember(container) { ModelsVmFactory(container) })
    val ui by vm.state.collectAsState()
    val connection by container.connectionState.collectAsState()
    val connected = connection is ConnectionState.Connected
    // Read when the screen opens and again whenever the connection comes back (which clears an old "unreachable").
    LaunchedEffect(connected) { if (connected) vm.onConnected() else if (ui.isEmpty) vm.refresh() }
    ModelsContent(
        ui = ui,
        connection = connection,
        onLoad = vm::load,
        onUnload = vm::requestUnload,
        onConfirmUnload = vm::confirmUnload,
        onDismissUnload = vm::dismissUnload,
    )
}

@Composable
internal fun ModelsContent(
    ui: ModelsUiState,
    connection: ConnectionState,
    onLoad: (String) -> Unit,
    onUnload: (String) -> Unit,
    onConfirmUnload: () -> Unit,
    onDismissUnload: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.models_title),
                Modifier.weight(1f),
                style = MaterialTheme.typography.headlineMedium,
            )
            ConnectionChip(connection)
        }
        // Outside the list: a failure is always on screen, whatever the list is scrolled to.
        ui.notice?.let { notice ->
            Text(
                stringResource(
                    when (notice) {
                        ModelsNotice.BUSY -> R.string.models_busy_error
                        ModelsNotice.NETWORK -> R.string.models_network_error
                        ModelsNotice.GENERIC -> R.string.models_generic_error
                    },
                ),
                color = ErrorRed,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
            )
        }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (ui.isEmpty) {
            item {
                if (ui.refreshing) {
                    CircularProgressIndicator(Modifier.padding(24.dp))
                } else {
                    Text(
                        stringResource(R.string.models_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        group(R.string.models_group_loading, ui.loading, ui, onLoad, onUnload)
        group(R.string.models_group_ready, ui.ready, ui, onLoad, onUnload)
        group(R.string.models_group_available, ui.available, ui, onLoad, onUnload)
    }
    }
    ui.pendingUnload?.let { pending ->
        AlertDialog(
            onDismissRequest = onDismissUnload,
            title = { Text(stringResource(R.string.models_unload_title, pending.name)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.models_unload_body))
                    if (pending.inflight > 0) {
                        Text(stringResource(R.string.models_unload_busy, pending.inflight), color = ErrorRed)
                    }
                }
            },
            confirmButton = { TextButton(onConfirmUnload) { Text(stringResource(R.string.models_unload)) } },
            dismissButton = { TextButton(onDismissUnload) { Text(stringResource(R.string.models_cancel)) } },
        )
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.group(
    titleRes: Int,
    models: List<ModelInfo>,
    ui: ModelsUiState,
    onLoad: (String) -> Unit,
    onUnload: (String) -> Unit,
) {
    if (models.isEmpty()) return
    item(key = "h$titleRes") { SectionLabel(stringResource(titleRes, models.size)) }
    items(models, key = { it.name }) { ModelCard(it, ui, onLoad, onUnload) }
}

@Composable
private fun ConnectionChip(connection: ConnectionState) {
    val (res, color) = when (connection) {
        is ConnectionState.Connected ->
            (if (connection.endpoint == EndpointKind.LAN) R.string.models_conn_connected_lan
            else R.string.models_conn_connected_public) to MaterialTheme.colorScheme.primary
        ConnectionState.Connecting -> R.string.models_conn_connecting to MaterialTheme.colorScheme.onSurfaceVariant
        is ConnectionState.Offline -> R.string.models_conn_offline to MaterialTheme.colorScheme.onSurfaceVariant
        ConnectionState.NeedsPairing -> R.string.models_conn_pairing to ErrorRed
    }
    StatusChip(stringResource(res), color)
}

@Composable
private fun ModelCard(
    model: ModelInfo,
    ui: ModelsUiState,
    onLoad: (String) -> Unit,
    onUnload: (String) -> Unit,
) {
    val acting = model.name in ui.acting
    val failed = model.state == ModelState.FAILED
    InfoCard(borderColor = if (failed) ErrorRed.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outlineVariant) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(model.name, style = MaterialTheme.typography.titleMedium)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (model.backend.isNotEmpty()) {
                        Text(
                            model.backend,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    StatusChip(stringResource(R.string.models_text), MaterialTheme.colorScheme.onSurfaceVariant)
                    if (model.vision) {
                        StatusChip(stringResource(R.string.models_vision), MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (model.verified) {
                        StatusChip(stringResource(R.string.models_verified), Amber, filled = true)
                    }
                    if (model.tuningActive) {
                        StatusChip(stringResource(R.string.models_tuning), Amber, filled = true)
                    }
                    if (model.name == ui.defaultText) {
                        StatusChip(stringResource(R.string.models_default_text), MaterialTheme.colorScheme.primary)
                    }
                    if (model.name == ui.defaultVision && model.name != ui.defaultText) {
                        StatusChip(stringResource(R.string.models_default_vision), MaterialTheme.colorScheme.primary)
                    }
                }
            }
            ModelAction(model, acting, onLoad, onUnload)
        }
        StateDetail(model)
    }
}

@Composable
private fun ModelAction(model: ModelInfo, acting: Boolean, onLoad: (String) -> Unit, onUnload: (String) -> Unit) {
    when (model.state) {
        ModelState.READY -> OutlinedButton({ onUnload(model.name) }, enabled = !acting) {
            Text(stringResource(R.string.models_unload))
        }
        ModelState.UNLOADED, ModelState.FAILED, ModelState.UNKNOWN ->
            Button({ onLoad(model.name) }, enabled = !acting) { Text(stringResource(R.string.models_load)) }
        ModelState.QUEUED, ModelState.UNLOADING -> StatusChip(
            stringResource(if (model.state == ModelState.QUEUED) R.string.models_queued else R.string.models_unloading),
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ModelState.LOADING -> Unit
    }
}

@Composable
private fun StateDetail(model: ModelInfo) {
    when (model.state) {
        ModelState.LOADING -> {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = Amber)
            val stage = model.loadingStage?.takeIf { it.isNotBlank() } ?: stringResource(R.string.models_starting)
            val seconds = (model.loadingElapsedS ?: 0.0).toInt()
            Text(
                stringResource(R.string.models_loading_stage, stage, seconds),
                style = MetricStyle.copy(fontSize = 13.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ModelState.FAILED -> Text(
            model.message?.takeIf { it.isNotBlank() } ?: stringResource(R.string.models_failed),
            style = MaterialTheme.typography.bodySmall,
            color = ErrorRed,
        )
        else -> Unit
    }
}
