package net.sisyphos.app.ui.models

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import net.sisyphos.app.AppContainer
import net.sisyphos.app.R
import net.sisyphos.app.data.ModelInfo
import net.sisyphos.app.debug.DebugSeed
import net.sisyphos.app.net.api.ModelState
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.components.Beside
import net.sisyphos.app.ui.components.ButtonKind
import net.sisyphos.app.ui.components.ConnectionLine
import net.sisyphos.app.ui.components.GroupTitle
import net.sisyphos.app.ui.components.PageBar
import net.sisyphos.app.ui.components.PageTitle
import net.sisyphos.app.ui.components.StoneButton
import net.sisyphos.app.ui.components.groupShape
import net.sisyphos.app.ui.components.pastTitle
import net.sisyphos.app.ui.stone.ClimbingStone
import net.sisyphos.app.ui.theme.Motion
import net.sisyphos.app.ui.theme.stone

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
        onDismissNotice = vm::dismissNotice,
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
    onDismissNotice: () -> Unit = {},
) {
    val list = rememberLazyListState()
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
    Column(Modifier.fillMaxSize()) {
        // Outside the list: a failure is always on screen, whatever the list is scrolled to.
        ui.notice?.let { notice ->
            Surface(
                Modifier.statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(), MaterialTheme.shapes.medium,
                MaterialTheme.colorScheme.errorContainer,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(
                            when (notice) {
                                ModelsNotice.BUSY -> R.string.models_busy_error
                                ModelsNotice.NETWORK -> R.string.models_network_error
                                ModelsNotice.GENERIC -> R.string.models_generic_error
                            },
                        ),
                        Modifier.weight(1f).padding(16.dp), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium,
                    )
                    IconButton(onDismissNotice) {
                        Icon(Icons.Outlined.Close, stringResource(R.string.models_notice_close), Modifier.size(20.dp), MaterialTheme.colorScheme.onErrorContainer)
                    }
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            item(key = "title") {
                val top = if (ui.notice == null) Modifier.statusBarsPadding() else Modifier
                PageTitle(stringResource(R.string.models_title), top.padding(top = 20.dp, bottom = 24.dp).offset(x = (-16).dp), line = { ConnectionLine(connection) })
            }
            if (ui.isEmpty) {
                item {
                    if (ui.refreshing) ClimbingStone(Modifier.padding(24.dp), height = 32.dp)
                    else Text(stringResource(R.string.models_empty), color = MaterialTheme.stone.muted)
                }
            } else if (ui.ready.isEmpty() && ui.loading.isEmpty()) {
                item(key = "none") {
                    Text(
                        stringResource(R.string.models_none_ready), Modifier.animateItem().padding(start = 4.dp, end = 4.dp, bottom = 20.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            models(R.string.models_loading_title, ui.loading, ui, onLoad, onUnload)
            models(R.string.models_ready_title, ui.ready, ui, onLoad, onUnload)
            models(R.string.models_available_title, ui.available, ui, onLoad, onUnload)
        }
    }
        PageBar(ui.notice == null && list.pastTitle(), stringResource(R.string.models_title))
    }
    ui.pendingUnload?.let { pending ->
        AlertDialog(
            onDismissRequest = onDismissUnload,
            title = { Text(stringResource(R.string.models_unload_title, pending.name)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.models_unload_body))
                    if (pending.inflight > 0) {
                        Text(stringResource(R.string.models_unload_busy, pending.inflight), color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = { TextButton(onConfirmUnload) { Text(stringResource(R.string.models_unload)) } },
            dismissButton = { TextButton(onDismissUnload) { Text(stringResource(R.string.models_cancel)) } },
        )
    }
}

/** A loaded model moves to its new group instead of vanishing from one and appearing in the other. */
private fun LazyListScope.models(title: Int, models: List<ModelInfo>, ui: ModelsUiState, onLoad: (String) -> Unit, onUnload: (String) -> Unit) {
    if (models.isEmpty()) return
    item(key = title, contentType = "title") { GroupTitle(stringResource(title), Modifier.animateItem()) }
    itemsIndexed(models, key = { _, model -> model.name }, contentType = { _, _ -> "model" }) { index, model ->
        val ready = model.state == ModelState.READY
        Surface(
            Modifier.animateItem(placementSpec = Motion.slide).fillMaxWidth().padding(bottom = if (index == models.lastIndex) 24.dp else 2.dp),
            groupShape(index, models.size),
            if (ready) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        ) { ModelRow(model, ui, onLoad, onUnload) }
    }
}

@Composable
private fun ModelRow(model: ModelInfo, ui: ModelsUiState, onLoad: (String) -> Unit, onUnload: (String) -> Unit) {
    val ready = model.state == ModelState.READY
    val text = if (ready) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    val quiet = if (ready) text.copy(alpha = 0.78f) else MaterialTheme.stone.muted
    Column(Modifier.animateContentSize(Motion.settle()).padding(16.dp)) {
        Beside({ ModelAction(model, model.name in ui.acting, onLoad, onUnload) }) {
            Text(model.name, style = MaterialTheme.typography.titleMedium, color = text)
            facts(model, ui).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = quiet) }
        }
        StateDetail(model, quiet)
    }
}

/** One plain line for what the model is, and one for each thing worth knowing about it. */
@Composable
private fun facts(model: ModelInfo, ui: ModelsUiState): List<String> {
    val kind = stringResource(if (model.vision) R.string.models_kind_vision else R.string.models_kind_text)
    return listOfNotNull(
        if (model.backend.isEmpty()) kind.replaceFirstChar { it.uppercase() } else stringResource(R.string.models_line, model.backend, kind),
        if (model.name == ui.defaultText) stringResource(R.string.models_role_text) else null,
        if (model.name == ui.defaultVision) stringResource(R.string.models_role_vision) else null,
        if (model.verified && model.vision) stringResource(R.string.models_note_verified) else null,
        if (model.tuningActive) stringResource(R.string.models_note_tuning) else null,
    )
}

@Composable
private fun ModelAction(model: ModelInfo, acting: Boolean, onLoad: (String) -> Unit, onUnload: (String) -> Unit) {
    when (model.state) {
        ModelState.READY -> StoneButton(stringResource(R.string.models_unload), { onUnload(model.name) }, kind = ButtonKind.QUIET, enabled = !acting)
        ModelState.UNLOADED, ModelState.FAILED, ModelState.UNKNOWN ->
            StoneButton(stringResource(R.string.models_load), { onLoad(model.name) }, kind = ButtonKind.QUIET, enabled = !acting)
        ModelState.QUEUED, ModelState.UNLOADING -> Text(
            stringResource(if (model.state == ModelState.QUEUED) R.string.models_queued else R.string.models_unloading),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.stone.working,
        )
        ModelState.LOADING -> Unit
    }
}

@Composable
private fun StateDetail(model: ModelInfo, quiet: Color) {
    when (model.state) {
        ModelState.LOADING -> Column {
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                ClimbingStone(height = 32.dp)
                val stage = model.loadingStage?.takeIf { it.isNotBlank() } ?: stringResource(R.string.models_starting)
                Text(
                    stringResource(R.string.chat_elapsed, stage, (model.loadingElapsedS ?: 0.0).toInt()),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.stone.working,
                )
            }
        }
        ModelState.FAILED -> Text(
            model.message?.takeIf { it.isNotBlank() } ?: stringResource(R.string.models_failed),
            Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
        )
        else -> Unit
    }
}
